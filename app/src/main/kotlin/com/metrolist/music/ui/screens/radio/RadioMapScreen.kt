/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.ui.screens.radio

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.metrolist.music.R
import com.metrolist.music.radio.RadioStation
import com.metrolist.music.ui.utils.focusHighlight
import androidx.compose.foundation.shape.CircleShape
import org.json.JSONArray

private const val MAP_BASE_URL = "https://github.com/russofranco86hot/FrMusic4all"

/** Full-screen world map where every pin is a radio station; tapping a pin offers to play it. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun RadioMapScreen(
    stations: List<RadioStation>,
    isLoading: Boolean,
    onPlay: (RadioStation) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onClose)

    val context = LocalContext.current
    val currentOnPlay by rememberUpdatedState(onPlay)
    val stationsByUuid = remember(stations) { stations.associateBy { it.stationuuid } }
    val currentStations by rememberUpdatedState(stationsByUuid)
    var pageLoaded by remember { mutableStateOf(false) }
    val playLabel = stringResource(R.string.radio_map_play)

    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    val webView = remember {
        WebView(context).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.userAgentString = settings.userAgentString + " FrMusic4all"
            webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                    timber.log.Timber.d("RadioMap: ${message.message()} (${message.sourceId()}:${message.lineNumber()})")
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    pageLoaded = true
                }

                // Keep the user inside the app (e.g. attribution links).
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = true
            }
            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun play(uuid: String) {
                        mainHandler.post { currentStations[uuid]?.let(currentOnPlay) }
                    }
                },
                "FrRadio",
            )
        }
    }

    DisposableEffect(webView) {
        webView.loadDataWithBaseURL(MAP_BASE_URL, buildMapHtml(context), "text/html", "utf-8", null)
        onDispose {
            webView.removeJavascriptInterface("FrRadio")
            webView.destroy()
        }
    }

    LaunchedEffect(pageLoaded, stations, playLabel) {
        if (!pageLoaded || stations.isEmpty()) return@LaunchedEffect
        val data = JSONArray()
        stations.forEach { st ->
            data.put(
                JSONArray()
                    .put(st.stationuuid)
                    .put(st.name.trim())
                    .put(st.geoLat)
                    .put(st.geoLong)
                    .put(st.country.orEmpty()),
            )
        }
        webView.evaluateJavascript("setStations($data, ${org.json.JSONObject.quote(playLabel)})", null)
    }

    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .background(Color(0xCC000000), CircleShape)
                    .focusHighlight(CircleShape)
                    .clickable(onClick = onClose)
                    .padding(10.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.arrow_back),
                    contentDescription = null,
                    tint = Color.White,
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.radio_map_title),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                modifier = Modifier
                    .background(Color(0xCC000000), CircleShape)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
        } else if (stations.isEmpty()) {
            Column(Modifier.align(Alignment.Center).padding(24.dp)) {
                Text(stringResource(R.string.radio_map_empty), color = Color.White)
            }
        }
    }
}

/** Leaflet and its cluster plugin ship inside the APK (assets/radio_map) so the page never depends on a CDN. */
private fun buildMapHtml(context: android.content.Context): String {
    fun asset(name: String) = context.assets.open("radio_map/$name").bufferedReader().use { it.readText() }
    val css = asset("leaflet.css") + asset("MarkerCluster.css") + asset("MarkerCluster.Default.css")
    val js = asset("leaflet.js") + "\n" + asset("leaflet.markercluster.js")
    return asset("map.html").replace("{{CSS}}") { css }.replace("{{JS}}") { js }
}
