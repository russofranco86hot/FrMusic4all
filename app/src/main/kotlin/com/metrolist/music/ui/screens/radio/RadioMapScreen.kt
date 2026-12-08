/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.ui.screens.radio

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metrolist.music.LocalPlayerAwareWindowInsets
import com.metrolist.music.R
import com.metrolist.music.radio.RadioStation
import com.metrolist.music.ui.utils.focusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

private const val TILE_SIZE_DP = 256.0
private const val MIN_ZOOM = 0.7f
private const val MAX_ZOOM = 17f
private const val CLUSTER_CELL_DP = 44.0
private const val TAP_RADIUS_DP = 28f

/** Station projected to Web-Mercator coordinates normalised to 0..1. */
private class MapPoint(val station: RadioStation, val x: Double, val y: Double)

private class MapCluster(val x: Double, val y: Double, val count: Int, val station: RadioStation)

private fun project(lat: Double, lon: Double): Pair<Double, Double> {
    val clamped = lat.coerceIn(-85.05, 85.05) * PI / 180.0
    val x = (lon + 180.0) / 360.0
    val y = (1.0 - ln(tan(clamped) + 1.0 / kotlin.math.cos(clamped)) / PI) / 2.0
    return x.coerceIn(0.0, 1.0) to y.coerceIn(0.0, 1.0)
}

/** Groups points in a world-anchored grid so clusters stay stable while panning. */
private fun buildClusters(points: List<MapPoint>, cell: Double): List<MapCluster> {
    class Acc(var sx: Double, var sy: Double, var n: Int, val first: RadioStation)

    val grid = HashMap<Long, Acc>()
    for (p in points) {
        val key = floor(p.x / cell).toLong() * 1_000_003L + floor(p.y / cell).toLong()
        val acc = grid[key]
        if (acc == null) {
            grid[key] = Acc(p.x, p.y, 1, p.station)
        } else {
            acc.sx += p.x
            acc.sy += p.y
            acc.n++
        }
    }
    return grid.values.map { MapCluster(it.sx / it.n, it.sy / it.n, it.n, it.first) }
}

private object TileLoader {
    @Volatile
    private var httpClient: OkHttpClient? = null

    /** Tiles are cached on disk (OSM sends cache headers), so revisiting the map is instant. */
    private fun client(context: android.content.Context): OkHttpClient =
        httpClient ?: synchronized(this) {
            httpClient ?: OkHttpClient.Builder()
                .cache(okhttp3.Cache(java.io.File(context.cacheDir, "radio_tiles"), 40L * 1024 * 1024))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
                .also { httpClient = it }
        }
    private val memory = LruCache<String, ImageBitmap>(160)

    fun cached(key: String): ImageBitmap? = memory.get(key)

    suspend fun load(context: android.content.Context, z: Int, x: Int, y: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        val key = "$z/$x/$y"
        memory.get(key)?.let { return@withContext it }
        val request = Request.Builder()
            .url("https://tile.openstreetmap.org/$key.png")
            .header("User-Agent", "FrMusic4all (Android radio map)")
            .build()
        try {
            client(context).newCall(request).execute().use { response ->
                val bytes = if (response.isSuccessful) response.body?.bytes() else null
                bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
            }?.also { memory.put(key, it) }
        } catch (e: Exception) {
            null
        }
    }
}

/** Inverts OpenStreetMap tiles and rotates the hue back, giving a dark map with natural sea/land colours. */
private val DarkMapFilter = ColorFilter.colorMatrix(
    ColorMatrix(
        floatArrayOf(
            0.574f, -1.43f, -0.144f, 0f, 255f,
            -0.426f, -0.43f, -0.144f, 0f, 255f,
            -0.426f, -1.43f, 0.856f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
)

/** Full-screen world map where every pin is a radio station; tapping a pin offers to play it. */
@Composable
fun RadioMapScreen(
    stations: List<RadioStation>,
    isLoading: Boolean,
    onPlay: (RadioStation) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onClose)

    val density = LocalDensity.current.density
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val textMeasurer = rememberTextMeasurer()
    val primary = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val bottomInset = LocalPlayerAwareWindowInsets.current.asPaddingValues().calculateBottomPadding()

    val points = remember(stations) {
        stations.mapNotNull { st ->
            val lat = st.geoLat
            val lon = st.geoLong
            if (lat == null || lon == null) null else project(lat, lon).let { MapPoint(st, it.first, it.second) }
        }
    }

    var zoom by remember { mutableFloatStateOf(2.2f) }
    var cx by remember { mutableDoubleStateOf(0.5) }
    var cy by remember { mutableDoubleStateOf(0.42) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var selected by remember { mutableStateOf<RadioStation?>(null) }
    val tiles = remember { mutableStateMapOf<String, ImageBitmap>() }
    val inFlight = remember { HashSet<String>() }

    fun worldPx(z: Float): Double = TILE_SIZE_DP * density * 2.0.pow(z.toDouble())

    fun visibleTiles(): List<Triple<Int, Int, Int>> {
        if (size.width == 0 || size.height == 0) return emptyList()
        val tz = floor(zoom.toDouble()).toInt().coerceIn(1, 17)
        val n = 1 shl tz
        val w = worldPx(zoom)
        val halfX = size.width / 2.0 / w
        val halfY = size.height / 2.0 / w
        val x0 = floor((cx - halfX) * n).toInt().coerceAtLeast(0)
        val x1 = floor((cx + halfX) * n).toInt().coerceAtMost(n - 1)
        val y0 = floor((cy - halfY) * n).toInt().coerceAtLeast(0)
        val y1 = floor((cy + halfY) * n).toInt().coerceAtMost(n - 1)
        val result = ArrayList<Triple<Int, Int, Int>>()
        for (x in x0..x1) for (y in y0..y1) result.add(Triple(tz, x, y))
        return result
    }

    var fitted by remember { mutableStateOf(false) }
    LaunchedEffect(size) {
        if (!fitted && size.width > 0) {
            fitted = true
            zoom = (ln(size.width / (TILE_SIZE_DP * density)) / ln(2.0)).toFloat().coerceIn(MIN_ZOOM, MAX_ZOOM)
            cy = 0.45
        }
    }

    LaunchedEffect(Unit) {
        snapshotFlow { visibleTiles() }.collect { wanted ->
            for ((z, x, y) in wanted) {
                val key = "$z/$x/$y"
                if (tiles.containsKey(key) || !inFlight.add(key)) continue
                val memoryHit = TileLoader.cached(key)
                if (memoryHit != null) {
                    tiles[key] = memoryHit
                    inFlight.remove(key)
                } else {
                    scope.launch {
                        TileLoader.load(appContext, z, x, y)?.let { tiles[key] = it }
                        inFlight.remove(key)
                    }
                }
            }
        }
    }

    val zoomBucket = (zoom * 2).toInt()
    val clusters = remember(points, zoomBucket) {
        buildClusters(points, CLUSTER_CELL_DP * density / worldPx(zoomBucket / 2f))
    }
    val currentClusters by rememberUpdatedState(clusters)

    Box(modifier = modifier.fillMaxSize().background(Color(0xFF0E1013))) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { size = it }
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, pan, gestureZoom, _ ->
                        val oldW = worldPx(zoom)
                        val newZoom = (zoom + (ln(gestureZoom.toDouble()) / ln(2.0)).toFloat())
                            .coerceIn(MIN_ZOOM, MAX_ZOOM)
                        val newW = worldPx(newZoom)
                        val px = cx + (centroid.x - size.width / 2.0) / oldW
                        val py = cy + (centroid.y - size.height / 2.0) / oldW
                        cx = (px - (centroid.x + pan.x - size.width / 2.0) / newW).coerceIn(0.0, 1.0)
                        cy = (py - (centroid.y + pan.y - size.height / 2.0) / newW).coerceIn(0.0, 1.0)
                        zoom = newZoom
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures { tap ->
                        val w = worldPx(zoom)
                        val radius = TAP_RADIUS_DP * density
                        var best: MapCluster? = null
                        var bestDist = Float.MAX_VALUE
                        for (c in currentClusters) {
                            val sx = (size.width / 2.0 + (c.x - cx) * w).toFloat()
                            val sy = (size.height / 2.0 + (c.y - cy) * w).toFloat()
                            val dx = sx - tap.x
                            val dy = sy - tap.y
                            val d = sqrt(dx * dx + dy * dy)
                            if (d < radius && d < bestDist) {
                                best = c
                                bestDist = d
                            }
                        }
                        val hit = best
                        if (hit == null) {
                            selected = null
                        } else if (hit.count == 1) {
                            selected = hit.station
                        } else {
                            selected = null
                            cx = hit.x
                            cy = hit.y
                            zoom = (zoom + 2f).coerceAtMost(MAX_ZOOM)
                        }
                    }
                },
        ) {
            val w = worldPx(zoom)
            val tz = floor(zoom.toDouble()).toInt().coerceIn(1, 17)
            val n = 1 shl tz
            val tilePx = w / n
            val originX = size.width / 2.0 - cx * w
            val originY = size.height / 2.0 - cy * w

            for ((z, x, y) in visibleTiles()) {
                val bitmap = tiles["$z/$x/$y"] ?: continue
                val left = originX + x * tilePx
                val top = originY + y * tilePx
                val dstSize = IntSize(kotlin.math.ceil(tilePx).toInt() + 1, kotlin.math.ceil(tilePx).toInt() + 1)
                drawImage(
                    image = bitmap,
                    dstOffset = IntOffset(left.toInt(), top.toInt()),
                    dstSize = dstSize,
                    colorFilter = DarkMapFilter,
                )
            }

            val margin = 40.0 * density
            for (c in clusters) {
                val sx = (originX + c.x * w).toFloat()
                val sy = (originY + c.y * w).toFloat()
                if (sx < -margin || sy < -margin || sx > size.width + margin || sy > size.height + margin) continue
                val center = Offset(sx, sy)
                if (c.count == 1) {
                    val isSelected = selected?.stationuuid == c.station.stationuuid
                    val r = (if (isSelected) 11f else 8f) * density
                    drawCircle(Color(0xFFE91E63), radius = r, center = center)
                    drawCircle(Color.White, radius = r, center = center, style = Stroke(width = 1.8f * density))
                } else {
                    val r = (11f + 2.2f * ln(c.count.toFloat())).coerceAtMost(20f) * density
                    drawCircle(primary.copy(alpha = 0.9f), radius = r, center = center)
                    drawCircle(Color.White, radius = r, center = center, style = Stroke(width = 1.5f * density))
                    val label = textMeasurer.measure(
                        c.count.toString(),
                        TextStyle(color = onPrimary, fontSize = 12.sp),
                    )
                    drawText(
                        label,
                        topLeft = Offset(sx - label.size.width / 2f, sy - label.size.height / 2f),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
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
            if (points.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.radio_map_count, points.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                    modifier = Modifier
                        .background(Color(0xCC000000), CircleShape)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        Text(
            text = "© OpenStreetMap contributors",
            fontSize = 10.sp,
            color = Color(0xAAFFFFFF),
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
        )

        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
        } else if (points.isEmpty()) {
            Text(
                text = stringResource(R.string.radio_map_empty),
                color = Color.White,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )
        }

        selected?.let { station ->
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = bottomInset + 12.dp),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = station.name.trim(),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                        Text(
                            text = listOfNotNull(station.state, station.country)
                                .filter { it.isNotBlank() }
                                .joinToString(", "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    Button(onClick = { onPlay(station) }) {
                        Text(stringResource(R.string.radio_map_play))
                    }
                }
            }
        }
    }
}
