/**
 * FrMusic4all Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.component

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.metrolist.music.LocalPlayerConnection
import com.metrolist.music.R
import com.metrolist.music.playback.AlexaCastManager
import com.metrolist.music.playback.BluetoothDeviceManager
import com.metrolist.music.playback.SpotifyConnectManager
import com.metrolist.music.playback.SpotifyZeroConfDiscovery
import com.metrolist.spotify.models.SpotifyDevice

@Composable
fun CastDevicePicker(
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val playerConnection = LocalPlayerConnection.current ?: return
    val mediaMetadata by playerConnection.mediaMetadata.collectAsStateWithLifecycle()

    var showAlexaLoginDialog by remember { mutableStateOf(false) }
    var pendingEchoNameAfterAlexaLogin by remember { mutableStateOf<String?>(null) }

    // Bluetooth & Watch state (strictly for the bottom Bluetooth/Watch section, never for Echo network casting)
    val bluetoothDevices by BluetoothDeviceManager.connectedDevices.collectAsStateWithLifecycle()
    val isScanningBt by BluetoothDeviceManager.isScanningBluetooth.collectAsStateWithLifecycle()

    // Alexa Cloud state (real designated Echo names + Multi-Room speaker groups like "ecoshows")
    val alexaDevices by AlexaCastManager.echoDevices.collectAsStateWithLifecycle()
    val isAlexaCasting by AlexaCastManager.isCasting.collectAsStateWithLifecycle()
    val activeAlexaDevice by AlexaCastManager.activeDevice.collectAsStateWithLifecycle()
    val isAlexaLoggedIn by AlexaCastManager.isLoggedIn.collectAsStateWithLifecycle()
    val isAlexaScanning by AlexaCastManager.isScanning.collectAsStateWithLifecycle()

    // Google Cast state
    val castHandler = playerConnection.service.castConnectionHandler
    val isGoogleCasting by castHandler?.isCasting?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(false) }
    val googleCastDeviceName by castHandler?.castDeviceName?.collectAsStateWithLifecycle() ?: remember { mutableStateOf<String?>(null) }

    // Spotify Connect state (network Wi-Fi / Cloud)
    val isSpotifyConnected by SpotifyConnectManager.isConnected.collectAsStateWithLifecycle()
    val connectedSpotifyDevice by SpotifyConnectManager.connectedDevice.collectAsStateWithLifecycle()
    val spotifyDevices by SpotifyConnectManager.availableDevices.collectAsStateWithLifecycle()
    val isSpotifyScanning by SpotifyConnectManager.isScanning.collectAsStateWithLifecycle()
    val isSpotifyLoggedIn by SpotifyConnectManager.isLoggedIn.collectAsStateWithLifecycle()

    // DLNA state
    val dlnaHandler = playerConnection.service.dlnaCastHandler
    val dlnaDevices by dlnaHandler?.discoveredDevices?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(emptyList()) }
    val isDlnaCasting by dlnaHandler?.isCasting?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(false) }
    val selectedDlnaDevice by dlnaHandler?.selectedDevice?.collectAsStateWithLifecycle() ?: remember { mutableStateOf<com.metrolist.music.playback.DlnaDevice?>(null) }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        BluetoothDeviceManager.init(context)
        BluetoothDeviceManager.refreshDevices()
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val missingPerms = mutableListOf<String>()
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                missingPerms.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (missingPerms.isNotEmpty()) {
                bluetoothPermissionLauncher.launch(missingPerms.toTypedArray())
            }
        }
        BluetoothDeviceManager.init(context)
        BluetoothDeviceManager.refreshDevices()
        AlexaCastManager.isConfigured(context)
        AlexaCastManager.fetchDevices(context)
        SpotifyConnectManager.scanDevices(context)
        dlnaHandler?.startDiscovery()
    }

    if (showAlexaLoginDialog) {
        AlexaWebViewLoginDialog(
            onDismiss = {
                showAlexaLoginDialog = false
                pendingEchoNameAfterAlexaLogin = null
            },
            onLoginSuccess = { cookies, host ->
                AlexaCastManager.saveAmazonCookies(context, cookies, host)
                val targetName = pendingEchoNameAfterAlexaLogin
                pendingEchoNameAfterAlexaLogin = null
                showAlexaLoginDialog = false

                if (targetName != null && mediaMetadata != null) {
                    Toast.makeText(
                        context,
                        "Cuenta vinculada. Enviando a $targetName…",
                        Toast.LENGTH_SHORT,
                    ).show()
                    onDismissRequest()
                    AlexaCastManager.castByEchoName(
                        context = context,
                        echoNameHint = targetName,
                        media = mediaMetadata,
                        onLocalPause = { playerConnection.player.pause() },
                    ) { _, msg ->
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                } else {
                    AlexaCastManager.fetchDevices(context)
                    Toast.makeText(
                        context,
                        "Cuenta de Amazon Alexa vinculada. Cargando tus Echo y grupos…",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier
            .padding(20.dp)
            .fillMaxWidth(0.95f),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(
                            if (isGoogleCasting || isSpotifyConnected || isAlexaCasting || isDlnaCasting) R.drawable.cast_connected
                            else R.drawable.cast
                        ),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.connect_to_device),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                }

                if (isSpotifyScanning || isAlexaScanning || isScanningBt) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    IconButton(
                        onClick = {
                            BluetoothDeviceManager.refreshDevices()
                            AlexaCastManager.fetchDevices(context)
                            SpotifyConnectManager.scanDevices(context)
                            dlnaHandler?.startDiscovery()
                        },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.replay),
                            contentDescription = stringResource(R.string.dlna_scanning),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 470.dp),
            ) {
                // Currently connected banner
                val activeDeviceName = when {
                    isGoogleCasting -> googleCastDeviceName ?: "Google Cast"
                    isAlexaCasting -> activeAlexaDevice?.name ?: alexaDevices.firstOrNull { it.isActive }?.name ?: "Amazon Echo (Red Wi-Fi)"
                    isSpotifyConnected -> connectedSpotifyDevice?.name ?: "Spotify Connect (Red Wi-Fi)"
                    isDlnaCasting -> selectedDlnaDevice?.name ?: "DLNA Speaker"
                    else -> null
                }

                if (activeDeviceName != null) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.padding(12.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.cast_connected),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(24.dp),
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column {
                                        Text(
                                            text = stringResource(R.string.connected),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                                        )
                                        Text(
                                            text = activeDeviceName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }

                                TextButton(
                                    onClick = {
                                        if (isGoogleCasting) castHandler?.disconnect()
                                        if (isSpotifyConnected) SpotifyConnectManager.disconnect { playerConnection.player.play() }
                                        if (isAlexaCasting) AlexaCastManager.disconnect(context)
                                        if (isDlnaCasting) dlnaHandler?.disconnect()
                                    },
                                ) {
                                    Text(
                                        text = stringResource(R.string.disconnect),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }

                // This phone item
                item {
                    val isLocalActive = !isGoogleCasting && !isSpotifyConnected && !isDlnaCasting && !isAlexaCasting
                    DeviceItemRow(
                        iconRes = R.drawable.music_note,
                        title = stringResource(R.string.this_phone),
                        subtitle = if (isLocalActive) stringResource(R.string.connected) else null,
                        isActive = isLocalActive,
                        onClick = {
                            if (isGoogleCasting) castHandler?.disconnect()
                            if (isSpotifyConnected) SpotifyConnectManager.disconnect { playerConnection.player.play() }
                            if (isAlexaCasting) AlexaCastManager.disconnect(context)
                            if (isDlnaCasting) dlnaHandler?.disconnect()
                            onDismissRequest()
                        },
                    )
                }

                // Google Cast section
                if (GoogleCastBridge.isAvailable) {
                    item {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                        DeviceItemRow(
                            iconRes = R.drawable.cast,
                            title = stringResource(R.string.google_cast_title),
                            subtitle = stringResource(R.string.google_cast_desc),
                            isActive = isGoogleCasting,
                            onClick = {
                                onDismissRequest()
                                GoogleCastBridge.showDialog(context)
                            },
                        )
                    }
                }

                // =========================================================================
                // Amazon Echo & Grupos Multi-Room (Red Wi-Fi / Cloud — NUNCA Bluetooth)
                // =========================================================================
                item {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "Amazon Echo • Grupos Multi-Room (Red Wi-Fi)",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (isAlexaLoggedIn) {
                            TextButton(
                                onClick = { showAlexaLoginDialog = true },
                            ) {
                                Text(
                                    text = "Actualizar cuenta",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }

                // Prompt to link Amazon Alexa account if not yet linked (so real names & "ecoshows" load)
                if (!isAlexaLoggedIn) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clickable { showAlexaLoginDialog = true },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(12.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_echo),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(24.dp),
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Vincular cuenta de Amazon Alexa",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                    Text(
                                        text = "Toca aquí para cargar los nombres designados de tus Echo y grupos Multi-Room (ej. «ecoshows») por red Wi-Fi",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                                    )
                                }
                            }
                        }
                    }
                }

                // 1. Amazon Alexa Cloud devices & Multi-Room Speaker Groups (e.g., "ecoshows")
                items(alexaDevices, key = { "alexa_${it.deviceId}" }) { alexaDev ->
                    val isActive = (isAlexaCasting && (activeAlexaDevice?.deviceId == alexaDev.deviceId || alexaDev.isActive)) ||
                            (isSpotifyConnected && connectedSpotifyDevice?.name?.equals(alexaDev.name, ignoreCase = true) == true)

                    val iconRes = if (alexaDev.isMultiRoomGroup) R.drawable.group else R.drawable.ic_echo
                    val subtitle = when {
                        alexaDev.isMultiRoomGroup -> "Grupo Multi-Room • Reproduce simultáneamente en todos (Red Wi-Fi)"
                        !alexaDev.isOnline -> "Amazon Echo • Fuera de línea"
                        else -> "Amazon Echo • Red Wi-Fi"
                    }

                    DeviceItemRow(
                        iconRes = iconRes,
                        title = alexaDev.name,
                        subtitle = subtitle,
                        isActive = isActive,
                        onClick = {
                            val currentUrl = playerConnection.player.currentMediaItem?.localConfiguration?.uri?.toString()
                            val label = if (alexaDev.isMultiRoomGroup) "grupo «${alexaDev.name}»" else alexaDev.name
                            Toast.makeText(
                                context,
                                "Conectando por red Wi-Fi a $label…",
                                Toast.LENGTH_SHORT,
                            ).show()
                            onDismissRequest()
                            AlexaCastManager.castToEchoOrGroup(
                                context = context,
                                targetDevice = alexaDev,
                                media = mediaMetadata,
                                streamUrl = currentUrl,
                                offsetMs = playerConnection.player.currentPosition.coerceAtLeast(0L),
                                onLocalPause = { playerConnection.player.pause() },
                            ) { _, msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                }

                // 2. Spotify Connect / Wi-Fi ZeroConf devices not already shown in alexaDevices
                val uniqueSpotifyNetworkDevices = spotifyDevices.filter { spDev ->
                    // Hide generic unauthenticated "SpotifyConnect" placeholders if user already loaded real Alexa devices
                    if (alexaDevices.isNotEmpty() && SpotifyZeroConfDiscovery.isGenericSpotifyConnectName(spDev.name)) {
                        return@filter false
                    }
                    alexaDevices.none { alexa ->
                        alexa.name.equals(spDev.name, ignoreCase = true) ||
                        alexa.name.lowercase().contains(spDev.name.lowercase()) ||
                        spDev.name.lowercase().contains(alexa.name.lowercase())
                    }
                }

                items(uniqueSpotifyNetworkDevices, key = { "sp_${it.id ?: it.name}" }) { device ->
                    val isCurrentActive = isSpotifyConnected && connectedSpotifyDevice?.id == device.id
                    val (iconRes, typeDesc) = getSpotifyDeviceDisplay(device)

                    DeviceItemRow(
                        iconRes = iconRes,
                        title = device.name,
                        subtitle = typeDesc,
                        isActive = isCurrentActive || device.isActive,
                        onClick = {
                            val isRadioOrLive = mediaMetadata?.id?.startsWith("radio:") == true ||
                                    mediaMetadata?.id?.startsWith("tv:") == true

                            // Live Radio stations cannot use Spotify Connect (it would play Spotify music instead).
                            // Always route Radio through Amazon Alexa Cloud (TuneIn / Alexa Radio).
                            if (isRadioOrLive) {
                                val currentUrl = playerConnection.player.currentMediaItem?.localConfiguration?.uri?.toString()
                                Toast.makeText(
                                    context,
                                    "Enviando radio por red Wi-Fi a ${device.name}…",
                                    Toast.LENGTH_SHORT,
                                ).show()
                                AlexaCastManager.castByEchoName(
                                    context = context,
                                    echoNameHint = device.name,
                                    media = mediaMetadata,
                                    streamUrl = currentUrl,
                                    onLocalPause = { playerConnection.player.pause() },
                                    onNeedLogin = {
                                        pendingEchoNameAfterAlexaLogin = device.name
                                        Toast.makeText(
                                            context,
                                            "Conecta tu cuenta de Amazon Alexa para reproducir la radio en ${device.name}",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        showAlexaLoginDialog = true
                                    },
                                ) { ok, msg ->
                                    if (ok) {
                                        onDismissRequest()
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                                return@DeviceItemRow
                            }

                            if (!isSpotifyLoggedIn && !isAlexaLoggedIn) {
                                pendingEchoNameAfterAlexaLogin = device.name
                                showAlexaLoginDialog = true
                                return@DeviceItemRow
                            }

                            Toast.makeText(
                                context,
                                "Conectando por red Wi-Fi a ${device.name}…",
                                Toast.LENGTH_SHORT,
                            ).show()
                            SpotifyConnectManager.connectToDevice(
                                device = device,
                                currentMedia = mediaMetadata,
                                onLocalPause = { playerConnection.player.pause() },
                                onSuccess = { name ->
                                    onDismissRequest()
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.playing_on, name),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                },
                                onError = { error ->
                                    if (isAlexaLoggedIn) {
                                        onDismissRequest()
                                        AlexaCastManager.castByEchoName(
                                            context = context,
                                            echoNameHint = device.name,
                                            media = mediaMetadata,
                                            onLocalPause = { playerConnection.player.pause() },
                                        ) { _, msg ->
                                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        }
                                    } else {
                                        pendingEchoNameAfterAlexaLogin = device.name
                                        Toast.makeText(
                                            context,
                                            "Vincula tu cuenta de Amazon Alexa para reproducir directamente en ${device.name}",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        showAlexaLoginDialog = true
                                    }
                                },
                            )
                        },
                    )
                }

                // DLNA section (if any local renderers found)
                if (dlnaDevices.isNotEmpty()) {
                    item {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                        Text(
                            text = stringResource(R.string.dlna_cast),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                        )
                    }

                    items(dlnaDevices) { device ->
                        val isCurrentActive = isDlnaCasting && selectedDlnaDevice?.id == device.id
                        DeviceItemRow(
                            iconRes = R.drawable.cast,
                            title = device.name,
                            subtitle = "DLNA Speaker (Red Wi-Fi)",
                            isActive = isCurrentActive,
                            onClick = {
                                dlnaHandler?.connect(device)
                                mediaMetadata?.let { dlnaHandler?.loadMedia(it) }
                                playerConnection.player.pause()
                                onDismissRequest()
                            },
                        )
                    }
                }

                // Smartwatch (Reloj) & Non-Echo Bluetooth Devices section
                val nonEchoBtDevices = bluetoothDevices.filter { !it.isEcho }
                item {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    Text(
                        text = stringResource(R.string.bluetooth_and_watch_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                }

                if (nonEchoBtDevices.isNotEmpty()) {
                    items(nonEchoBtDevices) { btDevice ->
                        val icon = if (btDevice.isWatch) R.drawable.ic_watch else R.drawable.volume_up
                        DeviceItemRow(
                            iconRes = icon,
                            title = btDevice.name,
                            subtitle = btDevice.typeDescription,
                            isActive = btDevice.isCurrentOutput,
                            onClick = {
                                onDismissRequest()
                                BluetoothDeviceManager.connectToEchoA2dp(context, btDevice) { connected, msg ->
                                    if (connected) {
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.playing_on, msg),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else {
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                        )
                    }
                }

                item {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                BluetoothDeviceManager.openMediaOutputPanel(context)
                                onDismissRequest()
                            }
                            .padding(vertical = 4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(12.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.volume_up),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.open_system_output_switcher),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.bluetooth_and_watch_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

/**
 * Embedded WebView dialog that signs into Amazon Alexa and extracts session cookies
 * so the app can fetch the user's real designated Echo names and Multi-Room speaker groups
 * (such as "ecoshows") and control playback over the network.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun AlexaWebViewLoginDialog(
    onDismiss: () -> Unit,
    onLoginSuccess: (cookies: String, host: String) -> Unit,
) {
    var isLoading by remember { mutableStateOf(true) }
    var loginCompleted by remember { mutableStateOf(false) }
    var hostFallbackIndex by remember { mutableStateOf(0) }
    val fallbackDeviceHosts = remember {
        listOf(
            "https://alexa.amazon.com",
            "https://pitangui.amazon.com",
            "https://layla.amazon.com",
        )
    }

    val alexaSigninUrl =
        "https://www.amazon.com/ap/signin" +
            "?openid.return_to=https%3A%2F%2Falexa.amazon.com%2Fapi%2Fdevices-v2%2Fdevice%3Fcached%3Dtrue" +
            "&openid.identity=http%3A%2F%2Fspecs.openid.net%2Fauth%2F2.0%2Fidentifier_select" +
            "&openid.assoc_handle=amzn_dp_project_dee_ios" +
            "&pageId=amzn_dp_project_dee_ios" +
            "&openid.mode=checkid_setup" +
            "&openid.claimed_id=http%3A%2F%2Fspecs.openid.net%2Fauth%2F2.0%2Fidentifier_select" +
            "&openid.ns=http%3A%2F%2Fspecs.openid.net%2Fauth%2F2.0"

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier
            .padding(12.dp)
            .fillMaxWidth(0.96f),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Conectar Amazon Alexa",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (isLoading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(480.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    factory = { ctx ->
                        val cookieManager = CookieManager.getInstance()
                        cookieManager.setAcceptCookie(true)

                        WebView(ctx).apply {
                            cookieManager.setAcceptThirdPartyCookies(this, true)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.databaseEnabled = true
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            settings.userAgentString = AlexaCastManager.ALEXA_APP_USER_AGENT

                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    isLoading = false
                                    if (loginCompleted || url == null) return

                                    val lowerUrl = url.lowercase()
                                    val isAuthPage = lowerUrl.contains("/ap/signin") ||
                                            lowerUrl.contains("/ap/mfa") ||
                                            lowerUrl.contains("/ap/cvf") ||
                                            lowerUrl.contains("/ap/challenge") ||
                                            lowerUrl.contains("/ap/ingsignin") ||
                                            lowerUrl.contains("/ap/register") ||
                                            lowerUrl.contains("/ap/forgotpassword") ||
                                            lowerUrl.contains("/ax/claim")

                                    if (isAuthPage) return

                                    cookieManager.flush()
                                    val cAlexa = cookieManager.getCookie("https://alexa.amazon.com").orEmpty()
                                    val cAmazon = cookieManager.getCookie("https://www.amazon.com").orEmpty()
                                    val cPitangui = cookieManager.getCookie("https://pitangui.amazon.com").orEmpty()
                                    val cLayla = cookieManager.getCookie("https://layla.amazon.com").orEmpty()
                                    val cCurrent = cookieManager.getCookie(url).orEmpty()

                                    val mergedCookies = listOf(cAmazon, cAlexa, cPitangui, cLayla, cCurrent)
                                        .filter { it.isNotBlank() }
                                        .joinToString("; ")

                                    val hasRealAuthCookie = mergedCookies.contains("at-main=") ||
                                            mergedCookies.contains("sess-at-main=") ||
                                            mergedCookies.contains("at-acb") ||
                                            mergedCookies.contains("sess-at-acb")

                                    if (lowerUrl.contains("devices-v2/device")) {
                                        view?.evaluateJavascript(
                                            "(function() { return document.body ? document.body.innerText : ''; })();"
                                        ) { rawJsResult ->
                                            if (loginCompleted) return@evaluateJavascript
                                            val unescaped = rawJsResult
                                                ?.removeSurrounding("\"")
                                                ?.replace("\\\"", "\"")
                                                ?.replace("\\n", "\n")
                                                ?.replace("\\\\", "\\")
                                                ?.trim()
                                                .orEmpty()

                                            val currentHost = fallbackDeviceHosts.getOrElse(hostFallbackIndex) { "https://alexa.amazon.com" }
                                            if (unescaped.startsWith("{") && unescaped.contains("\"devices\"")) {
                                                val loaded = AlexaCastManager.onWebViewDevicesJsonReceived(
                                                    context = ctx,
                                                    rawJson = unescaped,
                                                    host = currentHost,
                                                    cookieHeader = mergedCookies,
                                                )
                                                if (loaded || hasRealAuthCookie) {
                                                    loginCompleted = true
                                                    onLoginSuccess(mergedCookies, currentHost)
                                                    return@evaluateJavascript
                                                }
                                            }

                                            // Try next regional Alexa host if this host didn't return devices
                                            if (hostFallbackIndex + 1 < fallbackDeviceHosts.size && hasRealAuthCookie) {
                                                hostFallbackIndex += 1
                                                val nextHost = fallbackDeviceHosts[hostFallbackIndex]
                                                view.loadUrl("$nextHost/api/devices-v2/device?cached=true")
                                            } else if (hasRealAuthCookie) {
                                                loginCompleted = true
                                                onLoginSuccess(mergedCookies, "https://alexa.amazon.com")
                                            }
                                        }
                                        return
                                    }

                                    if (hasRealAuthCookie) {
                                        // Navigate the authenticated WebView to devices-v2/device to capture the JSON & CSRF
                                        val targetHost = fallbackDeviceHosts.getOrElse(hostFallbackIndex) { "https://alexa.amazon.com" }
                                        view?.loadUrl("$targetHost/api/devices-v2/device?cached=true")
                                    }
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): Boolean = false
                            }

                            loadUrl(alexaSigninUrl)
                        }
                    },
                )
            }
        },
        confirmButton = {},
    )
}

@Composable
private fun DeviceItemRow(
    iconRes: Int,
    title: String,
    subtitle: String?,
    isActive: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        else MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                        if (isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
                        else MaterialTheme.colorScheme.surfaceVariant
                    ),
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = if (isActive) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                    color = if (isActive) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (isActive) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
        }
    }
}

private fun getSpotifyDeviceDisplay(device: SpotifyDevice): Pair<Int, String> {
    val isGroup = device.type.equals("CastGroup", ignoreCase = true) ||
            device.type.equals("AVR", ignoreCase = true) ||
            SpotifyZeroConfDiscovery.isLikelySpeakerGroupName(device.name)
    if (isGroup) {
        return Pair(R.drawable.group, "Grupo Multi-Room • Reproduce simultáneamente en todos (Red Wi-Fi)")
    }

    val lowerName = device.name.lowercase()
    val isEcho = lowerName.contains("echo") || lowerName.contains("alexa") || lowerName.contains("dot") || lowerName.contains("pop") || lowerName.contains("show")

    return when {
        isEcho -> Pair(R.drawable.ic_echo, "Amazon Echo • Red Wi-Fi")
        device.type.equals("Computer", ignoreCase = true) -> Pair(R.drawable.spotify, "Computadora • Spotify Connect")
        device.type.equals("Smartphone", ignoreCase = true) -> Pair(R.drawable.music_note, "Teléfono • Spotify Connect")
        device.type.equals("TV", ignoreCase = true) -> Pair(R.drawable.ic_tv, "Smart TV • Red Wi-Fi")
        else -> Pair(R.drawable.volume_up, "Altavoz inteligente • Red Wi-Fi")
    }
}
