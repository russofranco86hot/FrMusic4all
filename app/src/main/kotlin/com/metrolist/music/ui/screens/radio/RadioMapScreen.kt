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

private const val MAP_BASE_URL = "https://frmusic4all.app/"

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
        webView.loadDataWithBaseURL(MAP_BASE_URL, MAP_HTML, "text/html", "utf-8", null)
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

private const val MAP_HTML = """<!DOCTYPE html>
<html><head>
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=5.0">
<link rel="stylesheet" href="https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.min.css">
<link rel="stylesheet" href="https://cdnjs.cloudflare.com/ajax/libs/leaflet.markercluster/1.5.3/MarkerCluster.min.css">
<link rel="stylesheet" href="https://cdnjs.cloudflare.com/ajax/libs/leaflet.markercluster/1.5.3/MarkerCluster.Default.min.css">
<style>
html,body,#map{height:100%;margin:0;background:#000}
.leaflet-tile-pane{filter:invert(1) hue-rotate(180deg) brightness(.85) contrast(.9)}
.leaflet-popup-content{margin:10px 12px;font-family:sans-serif}
.play{margin-top:8px;padding:8px 14px;border:0;border-radius:16px;background:#6750A4;color:#fff;font-size:14px}
</style>
</head><body><div id="map"></div>
<script src="https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.min.js"></script>
<script src="https://cdnjs.cloudflare.com/ajax/libs/leaflet.markercluster/1.5.3/leaflet.markercluster.min.js"></script>
<script>
var map=L.map('map',{worldCopyJump:true,minZoom:2}).setView([20,0],2);
L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:18,attribution:'&copy; OpenStreetMap'}).addTo(map);
var cluster=L.markerClusterGroup({chunkedLoading:true,maxClusterRadius:50});
map.addLayer(cluster);
function esc(s){return String(s).replace(/[&<>"']/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]})}
function setStations(list,playLabel){
  cluster.clearLayers();
  var markers=[];
  list.forEach(function(s){
    var m=L.circleMarker([s[2],s[3]],{radius:7,color:'#fff',weight:1.5,fillColor:'#E91E63',fillOpacity:.9});
    var node=document.createElement('div');
    node.innerHTML='<b>'+esc(s[1])+'</b><br>'+esc(s[4])+'<br>';
    var b=document.createElement('button');
    b.className='play';b.textContent=playLabel;
    b.onclick=function(){FrRadio.play(s[0]);map.closePopup();};
    node.appendChild(b);
    m.bindPopup(node);
    markers.push(m);
  });
  cluster.addLayers(markers);
}
</script></body></html>"""
