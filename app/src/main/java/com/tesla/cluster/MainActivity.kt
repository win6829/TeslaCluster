package com.tesla.cluster

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Paint
import android.graphics.Typeface
import android.location.Geocoder
import android.location.Location
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

enum class WeatherType(val label: String, val dayIcon: String, val nightIcon: String) {
    CLEAR("맑음", "☀️", "🌕"),
    CLOUDY("구름", "☁️", "☁️"),
    RAIN("비", "🌧️", "🌧️"),
    SNOW("눈", "❄️", "❄️")
}

enum class ClusterTheme {
    NEON_IONIQ,
    CHRISTMAS,
    MAP_SPLIT,
    CHERRY_BLOSSOM
}

// ==========================================
// 1. 터널 관성 주행 필터
// ==========================================
data class FilteredMotion(
    val speedKmh: Float,
    val addedDistanceMeters: Float,
    val isTunnelMode: Boolean
)

class TunnelInertiaFilter {
    private var lastValidSpeedKmh: Float = 0f
    private var lastValidLocation: Location? = null
    private var lastGpsTimeMs: Long = 0L
    private var lastTickTimeMs: Long = 0L

    fun onLocationUpdate(loc: Location, nowMs: Long = System.currentTimeMillis()): FilteredMotion {
        val isGoodGps = loc.accuracy in 0.1f..30f
        if (!isGoodGps) {
            return onTick(nowMs)
        }

        val rawSpeed = if (loc.hasSpeed()) loc.speed * 3.6f else 0f
        val currentSpeedKmh = if (rawSpeed < 1.5f) 0f else rawSpeed
        var addedDist = 0f

        lastValidLocation?.let { prev ->
            val dtSec = ((nowMs - lastGpsTimeMs) / 1000f).coerceAtLeast(0.1f)
            val dist = prev.distanceTo(loc)
            val maxReasonableDist = max(150f, dtSec * 80f)
            if (dist in 1.0f..maxReasonableDist) {
                addedDist = dist
            }
        }

        lastValidLocation = loc
        lastValidSpeedKmh = currentSpeedKmh
        lastGpsTimeMs = nowMs
        lastTickTimeMs = nowMs

        return FilteredMotion(
            speedKmh = currentSpeedKmh,
            addedDistanceMeters = addedDist,
            isTunnelMode = false
        )
    }

    fun onTick(nowMs: Long = System.currentTimeMillis()): FilteredMotion {
        if (lastGpsTimeMs == 0L) return FilteredMotion(0f, 0f, false)

        val gapMs = nowMs - lastGpsTimeMs
        if (gapMs > 1500L && lastValidSpeedKmh >= 15f) {
            val dtSec = ((nowMs - lastTickTimeMs) / 1000f).coerceIn(0f, 2f)
            lastTickTimeMs = nowMs

            val decaySec = ((gapMs - 3000L).coerceAtLeast(0L)) / 1000f
            val holdSpeedKmh = (lastValidSpeedKmh - decaySec * 1.5f).coerceAtLeast(0f)
            val estimatedDist = (holdSpeedKmh / 3.6f) * dtSec

            return FilteredMotion(
                speedKmh = holdSpeedKmh,
                addedDistanceMeters = estimatedDist,
                isTunnelMode = true
            )
        }

        lastTickTimeMs = nowMs
        return FilteredMotion(lastValidSpeedKmh, 0f, false)
    }
}

// ==========================================
// 2. 공공데이터 과속카메라 매니저 (정밀 필터 + 속도 기반 오탐 차단)
// ==========================================
data class SpeedCamera(
    val lat: Double,
    val lon: Double,
    val limitKmh: Int,
    val type: String,
    val roadType: String = "",
    val roadName: String = "",
    val linkBearing: Double = -1.0
) {
    val isHighway: Boolean
        get() = roadType.contains("고속") ||
            roadName.contains("고속도로") ||
            roadName.contains("고속국도")
}

data class ActiveCameraAlert(
    val camera: SpeedCamera,
    val distanceMeters: Int,
    val isOverspeed: Boolean
)

enum class DbUpdateState { IDLE, UPDATING, SUCCESS, FAILED }

class SpeedCameraManager(private val context: Context) {
    companion object {
        private const val VERSION_URL =
            "https://raw.githubusercontent.com/win6829/TeslaCluster/main/app/src/main/assets/version.json"
        private const val CAMERAS_URL =
            "https://raw.githubusercontent.com/win6829/TeslaCluster/main/app/src/main/assets/cameras.json"
        private const val PREFS_NAME = "camera_db_prefs"
        private const val KEY_LAST_CHECK = "last_check_ms"
        private const val KEY_VERSION = "db_version"
        private const val ONE_WEEK_MS = 7L * 24L * 60L * 60L * 1000L
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val localFile = File(context.filesDir, "cameras.json")

    @Volatile
    private var cameras: List<SpeedCamera> = emptyList()

    private val _updateState = MutableStateFlow(DbUpdateState.IDLE)
    val updateState: StateFlow<DbUpdateState> = _updateState

    suspend fun initAndCheckUpdate(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (cameras.isEmpty()) {
            loadLocalOrAssetDb()
        }

        val now = System.currentTimeMillis()
        val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (!force && (now - lastCheck) < ONE_WEEK_MS) return@withContext

        if (_updateState.value == DbUpdateState.UPDATING) return@withContext
        _updateState.value = DbUpdateState.UPDATING

        try {
            val versionJson = fetchText(VERSION_URL)
            val remoteVersion = JSONObject(versionJson).optString("version", "")
            val currentVersion = prefs.getString(KEY_VERSION, "") ?: ""

            if (remoteVersion.isNotEmpty() && (force || remoteVersion != currentVersion)) {
                val camerasJson = fetchText(CAMERAS_URL)
                val parsed = parseCameras(camerasJson)
                if (parsed.isNotEmpty()) {
                    localFile.writeText(camerasJson)
                    cameras = parsed
                    prefs.edit()
                        .putString(KEY_VERSION, remoteVersion)
                        .putLong(KEY_LAST_CHECK, now)
                        .apply()
                }
            } else {
                prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
            }
            _updateState.value = DbUpdateState.SUCCESS
        } catch (_: Exception) {
            _updateState.value = DbUpdateState.FAILED
        }
    }

    private fun loadLocalOrAssetDb() {
        try {
            val text = when {
                localFile.exists() -> localFile.readText()
                else -> context.assets.open("cameras.json").bufferedReader().use { it.readText() }
            }
            cameras = parseCameras(text)
        } catch (_: Exception) {
            cameras = emptyList()
        }
    }

    private fun isSpeedEnforcementType(type: String): Boolean {
        val t = type.trim()
        return t == "1" || t == "2" || t == "3" ||
            t == "01" || t == "02" || t == "03" ||
            t.contains("과속") || t.contains("신호") || t.contains("구간")
    }

    private fun parseCameras(jsonText: String): List<SpeedCamera> {
        val arr = JSONArray(jsonText)
        val result = ArrayList<SpeedCamera>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val limit = obj.optInt("limit", 0)
            if (limit <= 0) continue

            val type = obj.optString("type", "과속")
            if (!isSpeedEnforcementType(type)) continue

            val lat = obj.optDouble("lat", Double.NaN)
            val lon = obj.optDouble("lon", Double.NaN)
            if (lat.isNaN() || lon.isNaN()) continue
            result.add(
                SpeedCamera(
                    lat = lat,
                    lon = lon,
                    limitKmh = limit,
                    type = type,
                    roadType = obj.optString("roadType", ""),
                    roadName = obj.optString("roadName", ""),
                    linkBearing = obj.optDouble("linkBearing", -1.0)
                )
            )
        }
        return result
    }

    private fun angularDiffDeg(a: Float, b: Float): Float {
        var diff = abs(((a - b) % 360f + 360f) % 360f)
        if (diff > 180f) diff = 360f - diff
        return diff
    }

    fun findNearestAheadCamera(
        currentLoc: Location,
        currentSpeedKmh: Float,
        currentRoadName: String = ""
    ): ActiveCameraAlert? {
        if (cameras.isEmpty()) return null

        val myBearing = if (currentLoc.hasBearing()) ((currentLoc.bearing % 360f) + 360f) % 360f else -1f
        val results = FloatArray(2)
        var bestCam: SpeedCamera? = null
        var bestDist = Float.MAX_VALUE

        for (cam in cameras) {
            if (abs(cam.lat - currentLoc.latitude) > 0.012 ||
                abs(cam.lon - currentLoc.longitude) > 0.015
            ) continue

            if (currentSpeedKmh >= 75f && cam.limitKmh <= 50) continue

            val maxAlertDist = if (cam.isHighway) 1000f else 500f

            Location.distanceBetween(
                currentLoc.latitude, currentLoc.longitude,
                cam.lat, cam.lon,
                results
            )
            val dist = results[0]
            if (dist > maxAlertDist || dist < 10f) continue

            if (myBearing >= 0f && currentSpeedKmh > 5f) {
                val bearingToCam = ((results[1] % 360f) + 360f) % 360f
                val headingToCamDiff = angularDiffDeg(myBearing, bearingToCam)

                val maxAngleDeg = if (cam.isHighway) 18f else 15f
                if (headingToCamDiff > maxAngleDeg) continue

                val crossTrackMeters = dist * sin(Math.toRadians(headingToCamDiff.toDouble())).toFloat()
                val maxCrossTrackMeters = if (cam.isHighway) 35f else 22f
                if (crossTrackMeters > maxCrossTrackMeters) continue

                if (currentSpeedKmh >= 55f && cam.limitKmh <= 30 && crossTrackMeters > 10f) continue

                if (cam.linkBearing in 0.0..360.0) {
                    val lkBear = cam.linkBearing.toFloat()
                    val forwardDiff = angularDiffDeg(myBearing, lkBear)
                    val reverseDiff = angularDiffDeg(myBearing, (lkBear + 180f) % 360f)
                    val axisDiff = min(forwardDiff, reverseDiff)

                    val maxAxisDiff = if (cam.isHighway) 25f else 30f
                    if (axisDiff > maxAxisDiff) continue
                }
            }

            if (dist < bestDist) {
                bestDist = dist
                bestCam = cam
            }
        }

        val target = bestCam ?: return null
        return ActiveCameraAlert(
            camera = target,
            distanceMeters = bestDist.toInt(),
            isOverspeed = currentSpeedKmh > target.limitKmh
        )
    }

    private fun fetchText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 8000
            requestMethod = "GET"
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }
}

private fun formatDriveTime(totalSeconds: Float): String {
    val sec = totalSeconds.toInt().coerceAtLeast(0)
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            TeslaClusterScreen()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUI()
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUI() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.let {
                    it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                    )
            }
        } catch (_: Exception) {
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun TeslaClusterScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("tesla_cluster_prefs", Context.MODE_PRIVATE) }

    val tunnelFilter = remember { TunnelInertiaFilter() }
    val cameraManager = remember { SpeedCameraManager(context) }
    val dbUpdateState by cameraManager.updateState.collectAsState()

    var currentTheme by remember {
        val savedName = prefs.getString("last_theme", ClusterTheme.NEON_IONIQ.name)
        val restoredTheme = try {
            ClusterTheme.valueOf(savedName ?: ClusterTheme.NEON_IONIQ.name)
        } catch (_: Exception) {
            ClusterTheme.NEON_IONIQ
        }
        mutableStateOf(restoredTheme)
    }
    val currentMaxSpeed = 240f

    var gpsSpeedKmh by remember { mutableFloatStateOf(0f) }
    var isTunnelMode by remember { mutableStateOf(false) }
    var activeCameraAlert by remember { mutableStateOf<ActiveCameraAlert?>(null) }

    var isTestDriving by remember { mutableStateOf(false) }
    var testSpeedKmh by remember { mutableFloatStateOf(0f) }
    var testAccelerating by remember { mutableStateOf(true) }

    var smoothSpeedKmh by remember { mutableFloatStateOf(0f) }
    var roadScrollPhase by remember { mutableFloatStateOf(0f) }
    var elapsedSec by remember { mutableFloatStateOf(0f) }

    var totalDistanceMeters by remember { mutableFloatStateOf(0f) }
    var tripDurationSec by remember { mutableFloatStateOf(0f) }
    var isTripRunning by remember { mutableStateOf(false) }

    var lastLocation by remember { mutableStateOf<Location?>(null) }
    var currentAddress by remember { mutableStateOf("위치 수신 대기 중...") }
    var currentRoadName by remember { mutableStateOf("") }
    var lastGeocodedLocation by remember { mutableStateOf<Location?>(null) }
    var currentTimeText by remember { mutableStateOf("") }
    var currentDateText by remember { mutableStateOf("") }
    var batteryPct by remember { mutableIntStateOf(88) }
    var isCharging by remember { mutableStateOf(true) }

    val initialIsDay = remember {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        hour in 6..18
    }
    var liveIsDay by remember { mutableStateOf(initialIsDay) }
    var manualIsDay by remember { mutableStateOf<Boolean?>(null) }

    var liveWeather by remember { mutableStateOf(WeatherType.CLEAR) }
    var manualWeather by remember { mutableStateOf<WeatherType?>(null) }
    var temperatureC by remember { mutableStateOf<Int?>(null) }
    var lastWeatherLocation by remember { mutableStateOf<Location?>(null) }
    var lastWeatherFetchMs by remember { mutableLongStateOf(0L) }

    val activeIsDay = manualIsDay ?: liveIsDay
    val activeWeather = manualWeather ?: liveWeather

    var hasLocationPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        hasLocationPermission = perms[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            perms[Manifest.permission.ACCESS_COARSE_LOCATION] == true
    }

    LaunchedEffect(Unit) {
        delay(300L)
        if (!hasLocationPermission) {
            try {
                permissionLauncher.launch(
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                )
            } catch (_: Exception) {
            }
        }
    }

    LaunchedEffect(Unit) {
        delay(1500L)
        cameraManager.initAndCheckUpdate(force = false)
    }

    LaunchedEffect(hasLocationPermission, isTestDriving) {
        while (true) {
            delay(250L)
            if (hasLocationPermission && !isTestDriving) {
                val motion = tunnelFilter.onTick()
                if (motion.isTunnelMode) {
                    isTunnelMode = true
                    gpsSpeedKmh = motion.speedKmh
                    totalDistanceMeters += motion.addedDistanceMeters
                } else {
                    isTunnelMode = false
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        val timeFormat = SimpleDateFormat("HH:mm", Locale.KOREA)
        val dateFormat = SimpleDateFormat("M월 d일 (E)", Locale.KOREA)
        while (true) {
            val now = Date()
            currentTimeText = timeFormat.format(now)
            currentDateText = dateFormat.format(now)
            delay(1000L)
        }
    }

    val latestMaxSpeed by rememberUpdatedState(currentMaxSpeed)
    LaunchedEffect(Unit) {
        var lastFrameNs = 0L

        while (true) {
            withFrameNanos { frameTimeNs ->
                if (lastFrameNs == 0L) {
                    lastFrameNs = frameTimeNs
                    return@withFrameNanos
                }
                val dtSec = ((frameTimeNs - lastFrameNs) / 1_000_000_000.0)
                    .toFloat()
                    .coerceIn(0.001f, 0.05f)
                lastFrameNs = frameTimeNs
                elapsedSec += dtSec

                val maxSpd = latestMaxSpeed

                if (isTestDriving) {
                    val rate = if (testAccelerating) 32f else 36f
                    if (testAccelerating) {
                        testSpeedKmh = (testSpeedKmh + rate * dtSec).coerceAtMost(maxSpd)
                        if (testSpeedKmh >= maxSpd) testAccelerating = false
                    } else {
                        testSpeedKmh = (testSpeedKmh - rate * dtSec).coerceAtLeast(0f)
                        if (testSpeedKmh <= 0f) testAccelerating = true
                    }
                } else {
                    testSpeedKmh = 0f
                }

                val rawTarget = if (isTestDriving) testSpeedKmh else gpsSpeedKmh
                val clampedTarget = rawTarget.coerceIn(0f, maxSpd)

                val smoothingRate = if (isTestDriving) 8.0f else 4.5f
                val alpha = (1f - exp(-smoothingRate * dtSec)).coerceIn(0f, 1f)
                val nextSpeed = smoothSpeedKmh + (clampedTarget - smoothSpeedKmh) * alpha
                smoothSpeedKmh = if (clampedTarget == 0f && nextSpeed < 0.25f) 0f else nextSpeed

                if (smoothSpeedKmh > 0.5f) {
                    val flowRate = (smoothSpeedKmh / 36f) * dtSec
                    roadScrollPhase = (roadScrollPhase + flowRate) % 1f
                    isTripRunning = true
                    if (isTestDriving) {
                        totalDistanceMeters += (smoothSpeedKmh / 3.6f) * dtSec
                    }
                }

                if (isTripRunning) {
                    tripDurationSec += dtSec
                }
            }
        }
    }

    val displayedSpeedInt = smoothSpeedKmh.roundToInt().coerceIn(0, 240)
    val effectiveCameraAlert = activeCameraAlert?.let {
        it.copy(isOverspeed = smoothSpeedKmh > it.camera.limitKmh)
    }

    val resetTrip = {
        totalDistanceMeters = 0f
        tripDurationSec = 0f
        isTripRunning = false
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                intent?.let {
                    val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    if (level >= 0 && scale > 0) {
                        batteryPct = (level * 100) / scale
                    }
                    val status = it.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                }
            }
        }
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Exception) {
        }
        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }

    val latestRoadName by rememberUpdatedState(currentRoadName)
    DisposableEffect(hasLocationPermission) {
        if (!hasLocationPermission) return@DisposableEffect onDispose {}

        val fusedClient = try {
            LocationServices.getFusedLocationProviderClient(context)
        } catch (_: Exception) {
            null
        }

        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                val motion = tunnelFilter.onLocationUpdate(loc)
                gpsSpeedKmh = motion.speedKmh
                totalDistanceMeters += motion.addedDistanceMeters
                isTunnelMode = motion.isTunnelMode

                lastLocation = loc
                activeCameraAlert = cameraManager.findNearestAheadCamera(
                    currentLoc = loc,
                    currentSpeedKmh = motion.speedKmh,
                    currentRoadName = latestRoadName
                )
            }
        }

        if (fusedClient != null) {
            try {
                val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 500L)
                    .setMinUpdateIntervalMillis(250L)
                    .build()
                fusedClient.requestLocationUpdates(locationRequest, callback, Looper.getMainLooper())
            } catch (_: Exception) {
                currentAddress = "GPS 서비스 초기화 대기"
            }
        }

        onDispose {
            try {
                fusedClient?.removeLocationUpdates(callback)
            } catch (_: Exception) {
            }
        }
    }

    LaunchedEffect(lastLocation) {
        val loc = lastLocation ?: return@LaunchedEffect
        val prevGeo = lastGeocodedLocation
        if (prevGeo == null || prevGeo.distanceTo(loc) > 120f) {
            lastGeocodedLocation = loc
            withContext(Dispatchers.IO) {
                try {
                    val geocoder = Geocoder(context, Locale.KOREA)
                    @Suppress("DEPRECATION")
                    val list = geocoder.getFromLocation(loc.latitude, loc.longitude, 1)
                    if (!list.isNullOrEmpty()) {
                        val addr = list[0]
                        val admin = addr.adminArea ?: ""
                        val locality = addr.locality ?: addr.subAdminArea ?: ""
                        val subLocality = addr.subLocality ?: ""
                        val thoroughfare = addr.thoroughfare ?: ""
                        currentRoadName = thoroughfare
                        currentAddress = listOf(admin, locality, subLocality, thoroughfare)
                            .filter { it.isNotBlank() }
                            .distinct()
                            .joinToString(" ")
                    }
                } catch (_: Exception) {
                    currentAddress = String.format(Locale.US, "%.4f, %.4f", loc.latitude, loc.longitude)
                }
            }
        }
    }

    LaunchedEffect(lastLocation) {
        val loc = lastLocation ?: return@LaunchedEffect
        val nowMs = System.currentTimeMillis()
        val prevLoc = lastWeatherLocation
        val shouldFetch = prevLoc == null ||
            (nowMs - lastWeatherFetchMs > 15 * 60 * 1000L) ||
            (prevLoc.distanceTo(loc) > 5000f)

        if (shouldFetch) {
            lastWeatherLocation = loc
            lastWeatherFetchMs = nowMs
            withContext(Dispatchers.IO) {
                try {
                    val urlStr = "https://api.open-meteo.com/v1/forecast?latitude=${loc.latitude}&longitude=${loc.longitude}&current_weather=true"
                    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000
                        readTimeout = 5000
                        requestMethod = "GET"
                    }
                    if (conn.responseCode == 200) {
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        val current = JSONObject(body).getJSONObject("current_weather")
                        val temp = current.getDouble("temperature").roundToInt()
                        val code = current.getInt("weathercode")
                        val isDayFlag = current.optInt("is_day", if (initialIsDay) 1 else 0)
                        temperatureC = temp
                        liveWeather = mapWeatherCode(code)
                        liveIsDay = (isDayFlag == 1)
                    }
                    conn.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }

    val toggleTheme = {
        val nextTheme = when (currentTheme) {
            ClusterTheme.NEON_IONIQ -> ClusterTheme.CHRISTMAS
            ClusterTheme.CHRISTMAS -> ClusterTheme.MAP_SPLIT
            ClusterTheme.MAP_SPLIT -> ClusterTheme.CHERRY_BLOSSOM
            ClusterTheme.CHERRY_BLOSSOM -> ClusterTheme.NEON_IONIQ
        }
        currentTheme = nextTheme
        prefs.edit().putString("last_theme", nextTheme.name).apply()
    }

    val toggleTestDrive = {
        if (!isTestDriving) {
            testSpeedKmh = smoothSpeedKmh
            testAccelerating = true
            isTestDriving = true
        } else {
            isTestDriving = false
        }
    }

    val isLightDayTheme = (currentTheme == ClusterTheme.NEON_IONIQ || currentTheme == ClusterTheme.MAP_SPLIT) && activeIsDay

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isLightDayTheme) Color(0xFFF3F6FA) else Color(0xFF000000))
    ) {
        when (currentTheme) {
            ClusterTheme.NEON_IONIQ -> {
                val bgTopColor by animateColorAsState(
                    targetValue = if (activeIsDay) Color(0xFFEAF2FA) else Color(0xFF020408),
                    animationSpec = tween(450), label = "t2_top"
                )
                val bgBottomColor by animateColorAsState(
                    targetValue = if (activeIsDay) Color(0xFFFFFFFF) else Color(0xFF050A14),
                    animationSpec = tween(450), label = "t2_bottom"
                )

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Brush.verticalGradient(listOf(bgTopColor, bgBottomColor)))
                ) {
                    Theme2SkyBackground(
                        weather = activeWeather,
                        isDay = activeIsDay,
                        elapsedSec = elapsedSec,
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(0.62f)
                    )

                    NeonHighwayRoadCanvas(
                        roadOffset = roadScrollPhase,
                        isDay = activeIsDay,
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(0.45f)
                            .align(Alignment.BottomCenter)
                    )

                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 28.dp)
                            .size(width = 200.dp, height = 112.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { toggleTheme() },
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawOval(
                                brush = Brush.radialGradient(
                                    colors = listOf(Color.Black.copy(alpha = if (activeIsDay) 0.35f else 0.85f), Color.Transparent),
                                    center = Offset(size.width / 2f, size.height * 0.88f),
                                    radius = size.width * 0.52f
                                ),
                                topLeft = Offset(size.width * 0.05f, size.height * 0.72f),
                                size = Size(size.width * 0.9f, size.height * 0.28f)
                            )
                        }
                        Image(
                            painter = painterResource(id = R.drawable.car_model3),
                            contentDescription = "Tesla Model 3 Highland",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    GradientSpeedometer240(
                        speed = smoothSpeedKmh,
                        displayedSpeedInt = displayedSpeedInt,
                        maxSpeed = 240f,
                        isDay = activeIsDay,
                        isTestDriving = isTestDriving,
                        onClickSpeedometer = toggleTestDrive,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 24.dp, top = 16.dp)
                            .size(275.dp)
                    )

                    CircularTripGauge(
                        distanceKm = totalDistanceMeters / 1000f,
                        driveTimeSec = tripDurationSec,
                        isDay = activeIsDay,
                        onResetTrip = resetTrip,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 24.dp, top = 16.dp)
                            .size(275.dp)
                    )
                }
            }

            ClusterTheme.CHRISTMAS -> {
                val xmasTopColor by animateColorAsState(
                    targetValue = if (activeIsDay) Color(0xFFFFF1F2) else Color(0xFF1A0306),
                    animationSpec = tween(450), label = "xmas_top"
                )
                val xmasBottomColor by animateColorAsState(
                    targetValue = if (activeIsDay) Color(0xFFFFE4E6) else Color(0xFF3A060D),
                    animationSpec = tween(450), label = "xmas_bottom"
                )

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Brush.verticalGradient(listOf(xmasTopColor, xmasBottomColor)))
                ) {
                    Theme2SkyBackground(
                        weather = activeWeather,
                        isDay = activeIsDay,
                        elapsedSec = elapsedSec,
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(0.62f)
                    )

                    ChristmasTreeHighwayRoadCanvas(
                        roadOffset = roadScrollPhase,
                        elapsedSec = elapsedSec,
                        isDay = activeIsDay,
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(0.45f)
                            .align(Alignment.BottomCenter)
                    )

                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 24.dp)
                            .size(width = 215.dp, height = 128.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { toggleTheme() },
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawOval(
                                brush = Brush.radialGradient(
                                    colors = listOf(Color.Black.copy(alpha = if (activeIsDay) 0.35f else 0.85f), Color.Transparent),
                                    center = Offset(size.width / 2f, size.height * 0.88f),
                                    radius = size.width * 0.52f
                                ),
                                topLeft = Offset(size.width * 0.05f, size.height * 0.72f),
                                size = Size(size.width * 0.9f, size.height * 0.28f)
                            )
                        }
                        Image(
                            painter = painterResource(id = R.drawable.sleigh_santa),
                            contentDescription = "Santa Sleigh",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    ChristmasRedSpeedometer240(
                        speed = smoothSpeedKmh,
                        displayedSpeedInt = displayedSpeedInt,
                        maxSpeed = 240f,
                        isDay = activeIsDay,
                        isTestDriving = isTestDriving,
                        elapsedSec = elapsedSec,
                        onClickSpeedometer = toggleTestDrive,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 24.dp, top = 16.dp)
                            .size(275.dp)
                    )

                    ChristmasTripGauge(
                        distanceKm = totalDistanceMeters / 1000f,
                        driveTimeSec = tripDurationSec,
                        isDay = activeIsDay,
                        elapsedSec = elapsedSec,
                        onResetTrip = resetTrip,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 24.dp, top = 16.dp)
                            .size(275.dp)
                    )
                }
            }

            ClusterTheme.MAP_SPLIT -> {
                val mapLat = lastLocation?.latitude ?: 37.5665
                val mapLng = lastLocation?.longitude ?: 126.9780
                var lastMapBearing by remember { mutableDoubleStateOf(0.0) }
                if (lastLocation?.hasBearing() == true && smoothSpeedKmh > 3f) {
                    lastMapBearing = lastLocation!!.bearing.toDouble()
                }

                val mapSplitBg by animateColorAsState(
                    targetValue = if (activeIsDay) Color(0xFFEEF4FA) else Color(0xFF030811),
                    animationSpec = tween(450), label = "ms_bg"
                )
                val mapSplitGlow by animateColorAsState(
                    targetValue = if (activeIsDay) Color(0xFFDCEAFB) else Color(0xFF081829),
                    animationSpec = tween(450), label = "ms_glow"
                )

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.radialGradient(
                                colors = listOf(mapSplitGlow, mapSplitBg),
                                center = Offset(0.35f, 0.5f),
                                radius = 1400f
                            )
                        )
                ) {
                    // 1. 우측 지도 (낮: 밝은 Voyager / 밤: Dark Matter + 야간 밝기 보정)
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxWidth(0.46f)
                            .fillMaxHeight()
                    ) {
                        MapLibreMapView(
                            lat = mapLat,
                            lng = mapLng,
                            bearing = lastMapBearing,
                            isDay = activeIsDay,
                            modifier = Modifier.fillMaxSize()
                        )

                        // 밤 모드일 때 다크 지도를 살짝 밝게 끌어올리는 리프트 레이어
                        if (!activeIsDay) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color(0xFFCBD5E1).copy(alpha = 0.09f))
                            )
                        }

                        // 내 위치 자동차 마커 (정중앙 고정)
                        MapCarLocationMarker(
                            isDay = activeIsDay,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .size(44.dp)
                        )

                        // 좌측 경계 부드러운 블러/페더링
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .fillMaxHeight()
                                .width(72.dp)
                                .background(
                                    Brush.horizontalGradient(
                                        0.0f to mapSplitBg,
                                        0.35f to mapSplitBg.copy(alpha = 0.78f),
                                        0.72f to mapSplitBg.copy(alpha = 0.25f),
                                        1.0f to Color.Transparent
                                    )
                                )
                        )

                        // 상단·하단 경계 페더링
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .height(56.dp)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(mapSplitBg.copy(alpha = 0.85f), Color.Transparent)
                                    )
                                )
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(40.dp)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Transparent, mapSplitBg.copy(alpha = 0.85f))
                                    )
                                )
                        )
                    }

                    // 2. 중앙: 네온 차선 + 레이더 파동 + 차량 뷰 (낮/밤 연동)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .offset(x = (-32).dp)
                            .fillMaxWidth(0.36f)
                            .fillMaxHeight(0.68f),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        MapSplitCenterRoadAndRadar(
                            roadOffset = roadScrollPhase,
                            elapsedSec = elapsedSec,
                            isDay = activeIsDay,
                            modifier = Modifier.fillMaxSize()
                        )

                        Box(
                            modifier = Modifier
                                .padding(bottom = 34.dp)
                                .size(width = 168.dp, height = 96.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) { toggleTheme() },
                            contentAlignment = Alignment.Center
                        ) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                drawOval(
                                    brush = Brush.radialGradient(
                                        colors = listOf(
                                            Color.Black.copy(alpha = if (activeIsDay) 0.35f else 0.85f),
                                            Color.Transparent
                                        ),
                                        center = Offset(size.width / 2f, size.height * 0.86f),
                                        radius = size.width * 0.52f
                                    ),
                                    topLeft = Offset(size.width * 0.06f, size.height * 0.70f),
                                    size = Size(size.width * 0.88f, size.height * 0.28f)
                                )
                            }
                            Image(
                                painter = painterResource(id = R.drawable.car_model3),
                                contentDescription = "Tesla Model 3",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }

                    // 3. 좌측: 은은한 글로우 + 낮/밤 연동 속도계
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 18.dp, top = 16.dp)
                            .size(278.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = if (activeIsDay) {
                                        listOf(
                                            Color(0xFF0284C7).copy(alpha = 0.12f),
                                            Color(0xFF38BDF8).copy(alpha = 0.04f),
                                            Color.Transparent
                                        )
                                    } else {
                                        listOf(
                                            Color(0xFF00D4FF).copy(alpha = 0.16f),
                                            Color(0xFF0077E6).copy(alpha = 0.05f),
                                            Color.Transparent
                                        )
                                    },
                                    center = Offset(size.width / 2f, size.height / 2f),
                                    radius = size.minDimension * 0.54f
                                )
                            )
                        }
                        GradientSpeedometer240(
                            speed = smoothSpeedKmh,
                            displayedSpeedInt = displayedSpeedInt,
                            maxSpeed = 240f,
                            isDay = activeIsDay,
                            isTestDriving = isTestDriving,
                            onClickSpeedometer = toggleTestDrive,
                            modifier = Modifier.size(264.dp)
                        )
                    }
                }
            }

            ClusterTheme.CHERRY_BLOSSOM -> {
                val sakuraTopColor by animateColorAsState(
                    targetValue = if (activeIsDay) Color(0xFFFFF5F8) else Color(0xFF09071A),
                    animationSpec = tween(450), label = "sakura_top"
                )
                val sakuraBottomColor by animateColorAsState(
                    targetValue = if (activeIsDay) Color(0xFFFCE7F3) else Color(0xFF1F1033),
                    animationSpec = tween(450), label = "sakura_bottom"
                )

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Brush.verticalGradient(listOf(sakuraTopColor, sakuraBottomColor)))
                ) {
                    CherryBlossomSkyBackground(
                        weather = activeWeather,
                        isDay = activeIsDay,
                        elapsedSec = elapsedSec,
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(0.62f)
                    )

                    CherryBlossomHighwayRoadCanvas(
                        roadOffset = roadScrollPhase,
                        elapsedSec = elapsedSec,
                        isDay = activeIsDay,
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(0.46f)
                            .align(Alignment.BottomCenter)
                    )

                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 28.dp)
                            .size(width = 200.dp, height = 112.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { toggleTheme() },
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawOval(
                                brush = Brush.radialGradient(
                                    colors = listOf(Color.Black.copy(alpha = if (activeIsDay) 0.32f else 0.82f), Color.Transparent),
                                    center = Offset(size.width / 2f, size.height * 0.88f),
                                    radius = size.width * 0.52f
                                ),
                                topLeft = Offset(size.width * 0.05f, size.height * 0.72f),
                                size = Size(size.width * 0.9f, size.height * 0.28f)
                            )
                        }
                        Image(
                            painter = painterResource(id = R.drawable.car_model3),
                            contentDescription = "Tesla Model 3 Highland",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    CherryBlossomSpeedometer240(
                        speed = smoothSpeedKmh,
                        displayedSpeedInt = displayedSpeedInt,
                        maxSpeed = 240f,
                        isDay = activeIsDay,
                        isTestDriving = isTestDriving,
                        onClickSpeedometer = toggleTestDrive,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 24.dp, top = 16.dp)
                            .size(275.dp)
                    )

                    CherryBlossomTripGauge(
                        distanceKm = totalDistanceMeters / 1000f,
                        driveTimeSec = tripDurationSec,
                        isDay = activeIsDay,
                        onResetTrip = resetTrip,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 24.dp, top = 16.dp)
                            .size(275.dp)
                    )

                    CherryBlossomPetalsOverlay(
                        elapsedSec = elapsedSec,
                        speedKmh = smoothSpeedKmh,
                        isDay = activeIsDay,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        SpeedLimitSignBadge(
            alert = effectiveCameraAlert,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 54.dp)
        )

        if (activeWeather == WeatherType.RAIN || activeWeather == WeatherType.SNOW) {
            WeatherPrecipitationOverlay(
                weather = activeWeather,
                isDay = activeIsDay,
                elapsedSec = elapsedSec,
                modifier = Modifier.fillMaxSize()
            )
        }

        val isXmas = currentTheme == ClusterTheme.CHRISTMAS
        val isCherry = currentTheme == ClusterTheme.CHERRY_BLOSSOM
        val topPrimaryText = when {
            isXmas -> if (activeIsDay) Color(0xFF3B0712) else Color(0xFFFFF1F2)
            isCherry -> if (activeIsDay) Color(0xFF4C0519) else Color(0xFFFFF1F5)
            isLightDayTheme -> Color(0xFF161A20)
            else -> Color.White
        }
        val topAccentText = when {
            isXmas -> if (activeIsDay) Color(0xFFBE123C) else Color(0xFFFDE047)
            isCherry -> if (activeIsDay) Color(0xFFDB2777) else Color(0xFFF472B6)
            isLightDayTheme -> Color(0xFF0284C7)
            else -> Color(0xFF22D3EE)
        }
        val topChipBg = when {
            isXmas -> if (activeIsDay) Color(0xE6FFF1F2) else Color(0xB3450A14)
            isCherry -> if (activeIsDay) Color(0xE6FFF5F8) else Color(0xB31E1136)
            isLightDayTheme -> Color(0xD9FFFFFF)
            else -> Color(0x990F172A)
        }
        val topChipBorder = when {
            isXmas -> if (activeIsDay) Color(0x66E11D48) else Color(0x66FB7185)
            isCherry -> if (activeIsDay) Color(0x66EC4899) else Color(0x66F472B6)
            isLightDayTheme -> Color(0x550284C7)
            else -> Color(0x5538BDF8)
        }
        val addressTextColor = when {
            isXmas -> if (activeIsDay) Color(0xFF881337) else Color(0xFFFECDD3)
            isCherry -> if (activeIsDay) Color(0xFF831843) else Color(0xFFFBCFE8)
            isLightDayTheme -> Color(0xFF475569)
            else -> Color(0xFF94A3B8)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = currentDateText,
                        color = topAccentText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = currentTimeText,
                        color = topPrimaryText,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    val batColor = when {
                        isCharging -> if (isXmas) Color(0xFF4ADE80) else topAccentText
                        batteryPct <= 20 -> Color(0xFFFF5252)
                        else -> when {
                            isXmas -> Color(0xFFFB7185)
                            isCherry -> if (activeIsDay) Color(0xFFBE185D) else Color(0xFFF9A8D4)
                            isLightDayTheme -> Color(0xFF0369A1)
                            else -> Color(0xFF38BDF8)
                        }
                    }
                    Text(
                        text = if (isCharging) "⚡ $batteryPct%" else "🔋 $batteryPct%",
                        color = batColor,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    CameraDbStatusBadge(
                        state = dbUpdateState,
                        chipBg = topChipBg,
                        chipBorder = topChipBorder,
                        textColor = topPrimaryText,
                        onManualUpdateClick = {
                            scope.launch { cameraManager.initAndCheckUpdate(force = true) }
                        }
                    )

                    Spacer(modifier = Modifier.width(6.dp))

                    val dayNightLabel = if (activeIsDay) "☀️ 낮" else "🌙 밤"
                    val dayNightTag = if (manualIsDay != null) "*" else ""
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .background(topChipBg, RoundedCornerShape(12.dp))
                            .border(1.dp, topChipBorder, RoundedCornerShape(12.dp))
                            .clickable {
                                manualIsDay = when (manualIsDay) {
                                    null -> !liveIsDay
                                    true -> false
                                    false -> null
                                }
                            }
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "$dayNightLabel$dayNightTag",
                            color = topPrimaryText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    Spacer(modifier = Modifier.width(6.dp))

                    val weatherIcon = if (activeIsDay) activeWeather.dayIcon else activeWeather.nightIcon
                    val tempText = temperatureC?.let { " ${it}°C" } ?: ""
                    val weatherTag = if (manualWeather != null) "*" else ""
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .background(topChipBg, RoundedCornerShape(12.dp))
                            .border(1.dp, topChipBorder, RoundedCornerShape(12.dp))
                            .clickable {
                                manualWeather = when (manualWeather) {
                                    null -> WeatherType.CLEAR
                                    WeatherType.CLEAR -> WeatherType.CLOUDY
                                    WeatherType.CLOUDY -> WeatherType.RAIN
                                    WeatherType.RAIN -> WeatherType.SNOW
                                    WeatherType.SNOW -> null
                                }
                            }
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "$weatherIcon ${activeWeather.label}$tempText$weatherTag",
                            color = topPrimaryText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    Spacer(modifier = Modifier.width(10.dp))

                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .background(
                                when {
                                    isTunnelMode -> Color(0xFF38BDF8)
                                    lastLocation != null -> Color(0xFF00E676)
                                    else -> Color(0xFFF59E0B)
                                },
                                CircleShape
                            )
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = when {
                            isTunnelMode -> "터널"
                            lastLocation != null -> "GPS"
                            else -> "탐색중"
                        },
                        color = if (isXmas) Color(0xFF4ADE80) else topAccentText,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (hasLocationPermission) "📍 $currentAddress" else "📍 위치 권한을 허용해주세요",
                    color = addressTextColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        OverspeedWarningOverlay(isOverspeed = effectiveCameraAlert?.isOverspeed == true)
    }
}

// ==========================================
// 3. 제한속도 표지판 (2배 크기) / 과속 경고 (1초마다 띠띠띠띡) / DB 배지
// ==========================================
@Composable
fun SpeedLimitSignBadge(
    alert: ActiveCameraAlert?,
    modifier: Modifier = Modifier
) {
    if (alert == null) return

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(136.dp)
                .clip(CircleShape)
                .background(Color.White)
                .border(width = 12.dp, color = Color(0xFFD32F2F), shape = CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = alert.camera.limitKmh.toString(),
                color = Color.Black,
                fontSize = if (alert.camera.limitKmh >= 100) 44.sp else 54.sp,
                fontWeight = FontWeight.ExtraBold
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "${alert.distanceMeters}m",
            color = if (alert.isOverspeed) Color(0xFFFF5252) else Color.White,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 4.dp)
        )
    }
}

@Composable
fun OverspeedWarningOverlay(isOverspeed: Boolean) {
    LaunchedEffect(isOverspeed) {
        if (!isOverspeed) return@LaunchedEffect
        val toneGen = try {
            ToneGenerator(AudioManager.STREAM_ALARM, 95)
        } catch (_: Exception) {
            null
        }
        try {
            while (true) {
                toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 70)
                delay(120L)
                toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 70)
                delay(120L)
                toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 70)
                delay(120L)
                toneGen?.startTone(ToneGenerator.TONE_PROP_ACK, 120)
                delay(640L)
            }
        } finally {
            toneGen?.release()
        }
    }

    if (!isOverspeed) return

    val infiniteTransition = rememberInfiniteTransition(label = "overspeed_blink")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.08f,
        targetValue = 0.42f,
        animationSpec = infiniteRepeatable(
            animation = tween(450, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "red_alpha"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        Color.Transparent,
                        Color(0xFFFF1744).copy(alpha = alpha)
                    )
                )
            )
    )
}

@Composable
fun CameraDbStatusBadge(
    state: DbUpdateState,
    chipBg: Color,
    chipBorder: Color,
    textColor: Color,
    onManualUpdateClick: () -> Unit
) {
    val label = when (state) {
        DbUpdateState.UPDATING -> "🔄 DB 업데이트 중..."
        DbUpdateState.SUCCESS -> "📷 DB 최신"
        DbUpdateState.FAILED -> "⚠️ DB 재시도"
        DbUpdateState.IDLE -> "📷 DB 갱신"
    }
    val bgColor = when (state) {
        DbUpdateState.UPDATING -> Color(0xFF0284C7).copy(alpha = 0.85f)
        DbUpdateState.FAILED -> Color(0xFFD32F2F).copy(alpha = 0.85f)
        else -> chipBg
    }
    val labelColor = if (state == DbUpdateState.UPDATING || state == DbUpdateState.FAILED) Color.White else textColor

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .background(bgColor, RoundedCornerShape(12.dp))
            .border(1.dp, chipBorder, RoundedCornerShape(12.dp))
            .clickable(enabled = state != DbUpdateState.UPDATING) { onManualUpdateClick() }
            .padding(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            color = labelColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

// ==========================================
// 이하 기존 테마 / 속도계 / 트립 / 날씨 UI 동일
// ==========================================
private fun DrawScope.drawChristmasWreathFrame(
    center: Offset,
    wreathRadius: Float,
    twinkle: Float
) {
    drawCircle(
        color = Color(0xFF14532D),
        radius = wreathRadius,
        center = center,
        style = Stroke(width = 14.dp.toPx())
    )

    val leafClusters = 36
    for (i in 0 until leafClusters) {
        val deg = i * (360f / leafClusters)
        val rad = Math.toRadians(deg.toDouble())
        val rOffset = if (i % 2 == 0) 2.5.dp.toPx() else -2.5.dp.toPx()
        val px = center.x + (cos(rad) * (wreathRadius + rOffset)).toFloat()
        val py = center.y + (sin(rad) * (wreathRadius + rOffset)).toFloat()

        val leafColor = when (i % 3) {
            0 -> Color(0xFF166534)
            1 -> Color(0xFF15803D)
            else -> Color(0xFF1E7E34)
        }
        drawCircle(
            color = leafColor,
            radius = 7.dp.toPx(),
            center = Offset(px, py)
        )
    }

    val ornamentCount = 12
    for (i in 0 until ornamentCount) {
        val deg = i * (360f / ornamentCount) + 15f
        val rad = Math.toRadians(deg.toDouble())
        val ox = center.x + (cos(rad) * wreathRadius).toFloat()
        val oy = center.y + (sin(rad) * wreathRadius).toFloat()

        if (i % 2 == 0) {
            drawCircle(
                color = Color(0xFFFACC15).copy(alpha = twinkle),
                radius = 4.2.dp.toPx(),
                center = Offset(ox, oy)
            )
            drawCircle(
                color = Color(0xFFFFFBEB).copy(alpha = twinkle),
                radius = 1.5.dp.toPx(),
                center = Offset(ox - 1.2.dp.toPx(), oy - 1.2.dp.toPx())
            )
        } else {
            drawCircle(
                color = Color(0xFFEF4444),
                radius = 3.2.dp.toPx(),
                center = Offset(ox - 2.dp.toPx(), oy)
            )
            drawCircle(
                color = Color(0xFFDC2626),
                radius = 3.2.dp.toPx(),
                center = Offset(ox + 2.dp.toPx(), oy + 1.5.dp.toPx())
            )
        }
    }

    val bowCenter = Offset(center.x, center.y + wreathRadius + 2.dp.toPx())
    val leftWing = Path().apply {
        moveTo(bowCenter.x, bowCenter.y)
        lineTo(bowCenter.x - 16.dp.toPx(), bowCenter.y - 8.dp.toPx())
        lineTo(bowCenter.x - 14.dp.toPx(), bowCenter.y + 8.dp.toPx())
        close()
    }
    val rightWing = Path().apply {
        moveTo(bowCenter.x, bowCenter.y)
        lineTo(bowCenter.x + 16.dp.toPx(), bowCenter.y - 8.dp.toPx())
        lineTo(bowCenter.x + 14.dp.toPx(), bowCenter.y + 8.dp.toPx())
        close()
    }
    drawPath(leftWing, color = Color(0xFFDC2626))
    drawPath(rightWing, color = Color(0xFFDC2626))
    drawCircle(color = Color(0xFFEF4444), radius = 4.5.dp.toPx(), center = bowCenter)
    drawCircle(color = Color(0xFFFACC15), radius = 1.8.dp.toPx(), center = bowCenter)
}

@Composable
fun ChristmasRedSpeedometer240(
    speed: Float,
    displayedSpeedInt: Int,
    maxSpeed: Float = 240f,
    isDay: Boolean,
    isTestDriving: Boolean,
    elapsedSec: Float,
    onClickSpeedometer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progress = (speed / maxSpeed).coerceIn(0f, 1f)
    val startAngle = 135f
    val maxSweep = 270f
    val currentSweep = progress * maxSweep

    val greenNumberColor = if (isDay) Color(0xFF15803D) else Color(0xFF22C55E)
    val subTextColor = if (isDay) Color(0xFF9F1239) else Color(0xFFFDA4AF)
    val ringColor = if (isDay) Color(0xFFDC2626) else Color(0xFFFF2E55)
    val goldAccent = Color(0xFFFACC15)
    val trackColor = if (isDay) Color(0xFFE11D48).copy(alpha = 0.16f) else Color.White.copy(alpha = 0.16f)
    val twinkle = 0.50f + 0.50f * ((sin(elapsedSec * 4.2f) + 1f) * 0.5f)

    Box(
        modifier = modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null
        ) { onClickSpeedometer() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val wreathRadius = size.minDimension / 2f - 10.dp.toPx()
            val radius = wreathRadius - 12.dp.toPx()
            val center = Offset(size.width / 2f, size.height / 2f)
            val arcTopLeft = Offset(center.x - radius, center.y - radius)
            val arcSize = Size(radius * 2f, radius * 2f)

            drawChristmasWreathFrame(center = center, wreathRadius = wreathRadius, twinkle = twinkle)

            drawArc(
                color = trackColor,
                startAngle = startAngle,
                sweepAngle = maxSweep,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            )

            if (currentSweep > 0.5f) {
                val sweepFrac = (currentSweep / 360f).coerceIn(0.01f, 0.76f)
                rotate(degrees = startAngle, pivot = center) {
                    drawArc(
                        brush = Brush.sweepGradient(
                            0.0f to ringColor.copy(alpha = 0.30f),
                            (sweepFrac * 0.85f) to ringColor,
                            sweepFrac to goldAccent,
                            (sweepFrac + 0.005f).coerceAtMost(1f) to Color.Transparent,
                            center = center
                        ),
                        startAngle = 0f,
                        sweepAngle = currentSweep,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = 5.5.dp.toPx(), cap = StrokeCap.Round)
                    )

                    val endRad = Math.toRadians(currentSweep.toDouble())
                    val innerR = radius * 0.62f
                    val pStart = Offset(
                        center.x + (cos(endRad) * innerR).toFloat(),
                        center.y + (sin(endRad) * innerR).toFloat()
                    )
                    val pEnd = Offset(
                        center.x + (cos(endRad) * radius).toFloat(),
                        center.y + (sin(endRad) * radius).toFloat()
                    )
                    drawLine(
                        color = if (isDay) Color(0xFFB91C1C) else Color(0xFFFFD1DC),
                        start = pStart,
                        end = pEnd,
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            val tickPaint = Paint().apply {
                color = if (isDay) android.graphics.Color.parseColor("#15803D") else android.graphics.Color.parseColor("#4ADE80")
                textSize = 9.5.sp.toPx()
                textAlign = Paint.Align.CENTER
                isAntiAlias = true
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }

            for (v in 0..240 step 10) {
                val isMajor = v % 20 == 0
                val angleDeg = startAngle + (v / maxSpeed) * maxSweep
                val rad = Math.toRadians(angleDeg.toDouble())

                val outerR = radius - 3.dp.toPx()
                val innerR = outerR - if (isMajor) 8.dp.toPx() else 4.dp.toPx()

                val tickCol = if (v <= speed) ringColor else trackColor.copy(alpha = 0.65f)
                drawLine(
                    color = tickCol,
                    start = Offset(center.x + (cos(rad) * innerR).toFloat(), center.y + (sin(rad) * innerR).toFloat()),
                    end = Offset(center.x + (cos(rad) * outerR).toFloat(), center.y + (sin(rad) * outerR).toFloat()),
                    strokeWidth = if (isMajor) 2.dp.toPx() else 1.2.dp.toPx()
                )

                if (isMajor) {
                    val labelR = radius - 19.dp.toPx()
                    val lx = center.x + (cos(rad) * labelR).toFloat()
                    val ly = center.y + (sin(rad) * labelR).toFloat() + 3.5.dp.toPx()
                    drawContext.canvas.nativeCanvas.drawText(v.toString(), lx, ly, tickPaint)
                }
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = if (displayedSpeedInt == 0) "N" else "D",
                color = greenNumberColor,
                fontSize = 26.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.SansSerif
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = if (isDay) "Xmas Day" else "Xmas Night",
                color = subTextColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.SansSerif
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "$displayedSpeedInt",
                color = greenNumberColor,
                fontSize = 60.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.SansSerif,
                letterSpacing = (-2).sp
            )
            Text(
                text = if (isTestDriving) "TEST" else "km/h",
                color = if (isTestDriving) Color(0xFF00C853) else subTextColor,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.SansSerif
            )
        }
    }
}

@Composable
fun ChristmasTripGauge(
    distanceKm: Float,
    driveTimeSec: Float,
    isDay: Boolean,
    elapsedSec: Float,
    onResetTrip: () -> Unit,
    modifier: Modifier = Modifier
) {
    val greenNumberColor = if (isDay) Color(0xFF15803D) else Color(0xFF22C55E)
    val subTextColor = if (isDay) Color(0xFF9F1239) else Color(0xFFFDA4AF)
    val accentColor = if (isDay) Color(0xFFE11D48) else Color(0xFFFF2E55)
    val trackColor = if (isDay) Color(0xFFE11D48).copy(alpha = 0.16f) else Color.White.copy(alpha = 0.16f)
    val twinkle = 0.50f + 0.50f * ((sin(elapsedSec * 4.2f) + 1f) * 0.5f)

    val tripProgress = ((distanceKm % 100f) / 100f).coerceIn(0f, 1f)

    Box(
        modifier = modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null
        ) { onResetTrip() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val wreathRadius = size.minDimension / 2f - 10.dp.toPx()
            val radius = wreathRadius - 12.dp.toPx()
            val center = Offset(size.width / 2f, size.height / 2f)
            val arcTopLeft = Offset(center.x - radius, center.y - radius)
            val arcSize = Size(radius * 2f, radius * 2f)

            drawChristmasWreathFrame(center = center, wreathRadius = wreathRadius, twinkle = twinkle)

            drawArc(
                color = trackColor,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            )

            drawArc(
                color = accentColor,
                startAngle = 135f,
                sweepAngle = 270f * tripProgress,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "TRIP A",
                color = accentColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = String.format(Locale.US, "%.1f", distanceKm),
                color = greenNumberColor,
                fontSize = 44.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.SansSerif
            )
            Text(
                text = "km",
                color = subTextColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = formatDriveTime(driveTimeSec),
                color = greenNumberColor,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "(터치하여 초기화)",
                color = subTextColor.copy(alpha = 0.75f),
                fontSize = 10.sp
            )
        }
    }
}

@Composable
fun ChristmasTreeHighwayRoadCanvas(
    roadOffset: Float,
    elapsedSec: Float,
    isDay: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val horizonY = h * 0.14f
        val centerX = w / 2f

        val roadTop = if (isDay) Color(0xFFFFE4E6) else Color(0xFF1F0509)
        val roadBottom = if (isDay) Color(0xFFFFF1F2) else Color(0xFF3A0710)
        drawRect(brush = Brush.verticalGradient(listOf(roadTop, roadBottom)))

        val glowColor = if (isDay) Color(0xFFE11D48).copy(alpha = 0.18f) else Color(0xFFFF2E55).copy(alpha = 0.28f)
        drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color.Transparent, glowColor, Color.Transparent),
                startX = centerX - w * 0.18f,
                endX = centerX + w * 0.18f
            )
        )

        val railColor = if (isDay) Color(0xFFBE123C) else Color(0xFFFF3355)
        drawLine(railColor, Offset(centerX - 18f, horizonY), Offset(w * 0.12f, h), strokeWidth = 3.5.dp.toPx())
        drawLine(railColor, Offset(centerX + 18f, horizonY), Offset(w * 0.88f, h), strokeWidth = 3.5.dp.toPx())

        val laneColor = if (isDay) Color(0xFFDC2626) else Color(0xFFFDE047)
        val dashCount = 7
        for (i in 0 until dashCount) {
            val tStartRaw = (i.toFloat() / dashCount + roadOffset) % 1f
            val tEndRaw = (tStartRaw + 0.07f).coerceAtMost(1f)
            val t1 = tStartRaw * tStartRaw
            val t2 = tEndRaw * tEndRaw

            val y1 = horizonY + t1 * (h - horizonY)
            val y2 = horizonY + t2 * (h - horizonY)

            val leftX1 = centerX - (12f + t1 * w * 0.20f)
            val leftX2 = centerX - (12f + t2 * w * 0.20f)
            val rightX1 = centerX + (12f + t1 * w * 0.20f)
            val rightX2 = centerX + (12f + t2 * w * 0.20f)

            val strokeW = (2f + t1 * 6f).dp.toPx()
            drawLine(color = laneColor, start = Offset(leftX1, y1), end = Offset(leftX2, y2), strokeWidth = strokeW, cap = StrokeCap.Round)
            drawLine(color = laneColor, start = Offset(rightX1, y1), end = Offset(rightX2, y2), strokeWidth = strokeW, cap = StrokeCap.Round)
        }

        val twinkleAlpha = 0.45f + 0.55f * ((sin(elapsedSec * 4.5f) + 1f) * 0.5f)
        val treeCount = 5
        for (i in 0 until treeCount) {
            val rawT = (i.toFloat() / treeCount + roadOffset) % 1f
            val p = rawT * rawT
            if (p < 0.04f) continue

            val treeY = horizonY + (h - horizonY) * p
            val scale = (0.25f + 1.15f * p) * (w / 1280f).coerceIn(0.65f, 1.35f) * 2.0f

            val leftEdgeX = (centerX - 18f) + (w * 0.12f - (centerX - 18f)) * p
            val rightEdgeX = (centerX + 18f) + (w * 0.88f - (centerX + 18f)) * p

            val leftTreeX = leftEdgeX - (42f * scale)
            val rightTreeX = rightEdgeX + (42f * scale)

            drawRoadsideChristmasTree(
                centerX = leftTreeX,
                baseY = treeY,
                scale = scale,
                twinkleAlpha = twinkleAlpha
            )
            drawRoadsideChristmasTree(
                centerX = rightTreeX,
                baseY = treeY,
                scale = scale,
                twinkleAlpha = twinkleAlpha
            )
        }
    }
}

private fun DrawScope.drawRoadsideChristmasTree(
    centerX: Float,
    baseY: Float,
    scale: Float,
    twinkleAlpha: Float
) {
    val trunkW = 9f * scale
    val trunkH = 14f * scale

    drawRect(
        color = Color(0xFF5C2D16),
        topLeft = Offset(centerX - trunkW / 2f, baseY - trunkH),
        size = Size(trunkW, trunkH)
    )

    val tierHeights = listOf(30f * scale, 24f * scale, 18f * scale)
    val tierWidths = listOf(48f * scale, 36f * scale, 24f * scale)
    var bottomY = baseY - trunkH

    for (tier in 0..2) {
        val th = tierHeights[tier]
        val tw = tierWidths[tier]
        val topY = bottomY - th

        val path = Path().apply {
            moveTo(centerX, topY)
            lineTo(centerX - tw / 2f, bottomY)
            lineTo(centerX + tw / 2f, bottomY)
            close()
        }
        drawPath(
            path = path,
            color = if (tier % 2 == 0) Color(0xFF14532D) else Color(0xFF166534)
        )

        drawLine(
            color = Color(0xFFF8FAFC).copy(alpha = 0.9f),
            start = Offset(centerX - tw / 2f, bottomY),
            end = Offset(centerX + tw / 2f, bottomY),
            strokeWidth = 2.2f * scale,
            cap = StrokeCap.Round
        )

        drawCircle(
            color = Color(0xFFFF2E55).copy(alpha = twinkleAlpha),
            radius = 2.8f * scale,
            center = Offset(centerX - tw * 0.18f, bottomY - th * 0.35f)
        )
        drawCircle(
            color = Color(0xFFFACC15).copy(alpha = twinkleAlpha),
            radius = 2.8f * scale,
            center = Offset(centerX + tw * 0.18f, bottomY - th * 0.45f)
        )

        bottomY = topY + th * 0.35f
    }

    drawCircle(
        color = Color(0xFFFACC15).copy(alpha = twinkleAlpha),
        radius = 4.5f * scale,
        center = Offset(centerX, bottomY + 3f * scale)
    )
}

private fun mapWeatherCode(code: Int): WeatherType = when (code) {
    0, 1 -> WeatherType.CLEAR
    2, 3, 45, 48 -> WeatherType.CLOUDY
    71, 73, 75, 77, 85, 86 -> WeatherType.SNOW
    else -> WeatherType.RAIN
}

private fun DrawScope.drawVolumetricCumulus(
    baseX: Float,
    baseY: Float,
    scale: Float,
    shadowColor: Color,
    bodyColor: Color,
    highlightColor: Color
) {
    val puffs = listOf(
        Triple(-56f, 12f, 34f),
        Triple(-26f, -8f, 44f),
        Triple(10f, -18f, 52f),
        Triple(46f, -4f, 42f),
        Triple(72f, 14f, 30f),
        Triple(2f, 14f, 40f)
    )

    puffs.forEach { (dx, dy, r) ->
        val cx = baseX + dx * scale
        val cy = baseY + (dy + 10f) * scale
        val rad = r * scale * 1.05f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(shadowColor, Color.Transparent),
                center = Offset(cx, cy),
                radius = rad
            ),
            radius = rad,
            center = Offset(cx, cy)
        )
    }

    puffs.forEach { (dx, dy, r) ->
        val cx = baseX + dx * scale
        val cy = baseY + dy * scale
        val rad = r * scale
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(bodyColor, bodyColor.copy(alpha = 0.45f), Color.Transparent),
                center = Offset(cx, cy - rad * 0.15f),
                radius = rad
            ),
            radius = rad,
            center = Offset(cx, cy)
        )
    }

    puffs.forEach { (dx, dy, r) ->
        val cx = baseX + (dx - 4f) * scale
        val cy = baseY + (dy - 10f) * scale
        val rad = r * scale * 0.72f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(highlightColor, Color.Transparent),
                center = Offset(cx, cy),
                radius = rad
            ),
            radius = rad,
            center = Offset(cx, cy)
        )
    }
}

@Composable
fun Theme2SkyBackground(
    weather: WeatherType,
    isDay: Boolean,
    elapsedSec: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height

        val skyColors = if (isDay) {
            when (weather) {
                WeatherType.CLEAR -> listOf(Color(0xFF64B5F6), Color(0xFFBBDEFB), Color(0xFFF5FAFF))
                WeatherType.CLOUDY -> listOf(Color(0xFF64748B), Color(0xFF94A3B8), Color(0xFFE2E8F0))
                WeatherType.RAIN -> listOf(Color(0xFF475569), Color(0xFF78909C), Color(0xFFCBD5E1))
                WeatherType.SNOW -> listOf(Color(0xFF94A3B8), Color(0xFFCBD5E1), Color(0xFFF8FAFC))
            }
        } else {
            when (weather) {
                WeatherType.CLEAR -> listOf(Color(0xFF000000), Color(0xFF040B1A))
                WeatherType.CLOUDY -> listOf(Color(0xFF090E17), Color(0xFF162032))
                WeatherType.RAIN -> listOf(Color(0xFF05080F), Color(0xFF0E1624))
                WeatherType.SNOW -> listOf(Color(0xFF0A111D), Color(0xFF1A2638))
            }
        }
        drawRect(brush = Brush.verticalGradient(skyColors))

        if (isDay) {
            if (weather == WeatherType.CLEAR) {
                val sunCenter = Offset(w * 0.65f, h * 0.22f)
                val pulse = 1f + sin(elapsedSec * 1.4f) * 0.03f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFFFFF59D).copy(alpha = 0.90f),
                            Color(0xFFFFD54F).copy(alpha = 0.42f),
                            Color(0xFF90CAF9).copy(alpha = 0.16f),
                            Color.Transparent
                        ),
                        center = sunCenter,
                        radius = h * 0.36f * pulse
                    ),
                    center = sunCenter,
                    radius = h * 0.36f * pulse
                )
                drawCircle(
                    color = Color(0xFFFFFDE7),
                    center = sunCenter,
                    radius = h * 0.062f
                )

                val whiteShadow = Color(0xFFCADAE8).copy(alpha = 0.65f)
                val whiteBody = Color(0xFFF5F9FD).copy(alpha = 0.94f)
                val whiteHi = Color(0xFFFFFFFF).copy(alpha = 1.0f)

                val drift = (elapsedSec * 13f) % (w + 320f)
                val shift1 = drift - 160f
                val shift2 = ((drift + (w + 320f) * 0.45f) % (w + 320f)) - 160f

                drawVolumetricCumulus(shift1, h * 0.26f, 0.95f, whiteShadow, whiteBody, whiteHi)
                drawVolumetricCumulus(shift2, h * 0.18f, 0.80f, whiteShadow, whiteBody, whiteHi)
            } else {
                val (shadowC, bodyC, hiC) = when (weather) {
                    WeatherType.SNOW -> Triple(
                        Color(0xFF64748B).copy(alpha = 0.80f),
                        Color(0xFF94A3B8).copy(alpha = 0.88f),
                        Color(0xFFE2E8F0).copy(alpha = 0.90f)
                    )
                    WeatherType.RAIN -> Triple(
                        Color(0xFF1E293B).copy(alpha = 0.92f),
                        Color(0xFF334155).copy(alpha = 0.90f),
                        Color(0xFF64748B).copy(alpha = 0.78f)
                    )
                    else -> Triple(
                        Color(0xFF283546).copy(alpha = 0.90f),
                        Color(0xFF475569).copy(alpha = 0.88f),
                        Color(0xFF78909C).copy(alpha = 0.78f)
                    )
                }
                val drift = (elapsedSec * 16f) % (w + 320f)
                val shift1 = drift - 160f
                val shift2 = ((drift + (w + 320f) * 0.30f) % (w + 320f)) - 160f
                val shift3 = ((drift + (w + 320f) * 0.62f) % (w + 320f)) - 160f
                val shift4 = ((drift + (w + 320f) * 0.85f) % (w + 320f)) - 160f

                drawVolumetricCumulus(shift1, h * 0.24f, 1.20f, shadowC, bodyC, hiC)
                drawVolumetricCumulus(shift2, h * 0.16f, 1.05f, shadowC, bodyC, hiC)
                drawVolumetricCumulus(shift3, h * 0.29f, 1.30f, shadowC, bodyC, hiC)
                drawVolumetricCumulus(shift4, h * 0.20f, 1.10f, shadowC, bodyC, hiC)
            }
        } else {
            if (weather == WeatherType.CLEAR) {
                for (i in 0 until 26) {
                    val sx = ((i * 173.3f) % 0.94f + 0.03f) * w
                    val sy = ((i * 89.7f) % 0.45f + 0.04f) * h
                    val twinkle = (0.35f + 0.65f * ((sin(elapsedSec * (1.5f + (i % 4) * 0.7f) + i) + 1f) * 0.5f))
                    drawCircle(
                        color = Color(0xFFE2F1FF).copy(alpha = twinkle),
                        center = Offset(sx, sy),
                        radius = (0.9f + (i % 3) * 0.5f).dp.toPx()
                    )
                }
                val moonCenter = Offset(w * 0.65f, h * 0.22f)
                val moonR = h * 0.058f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0xFFFFF8DC).copy(alpha = 0.45f), Color.Transparent),
                        center = moonCenter,
                        radius = moonR * 3.5f
                    ),
                    center = moonCenter,
                    radius = moonR * 3.5f
                )
                drawCircle(color = Color(0xFFFFFBEB), center = moonCenter, radius = moonR)
            } else {
                val shadowC = Color(0xFF0B111C).copy(alpha = 0.88f)
                val bodyC = Color(0xFF1E293B).copy(alpha = 0.85f)
                val hiC = Color(0xFF334155).copy(alpha = 0.68f)
                val drift = (elapsedSec * 14f) % (w + 320f)
                val shift1 = drift - 160f
                val shift2 = ((drift + (w + 320f) * 0.35f) % (w + 320f)) - 160f
                val shift3 = ((drift + (w + 320f) * 0.68f) % (w + 320f)) - 160f

                drawVolumetricCumulus(shift1, h * 0.25f, 1.20f, shadowC, bodyC, hiC)
                drawVolumetricCumulus(shift2, h * 0.18f, 1.00f, shadowC, bodyC, hiC)
                drawVolumetricCumulus(shift3, h * 0.30f, 1.30f, shadowC, bodyC, hiC)
            }
        }
    }
}

@Composable
fun NeonHighwayRoadCanvas(
    roadOffset: Float,
    isDay: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val horizonY = 0f
        val centerX = w / 2f

        val roadTop = if (isDay) Color(0xFFD5E3F2) else Color(0xFF040914)
        val roadBottom = if (isDay) Color(0xFFECF3FA) else Color(0xFF071529)
        drawRect(brush = Brush.verticalGradient(listOf(roadTop, roadBottom)))

        val glowColor = if (isDay) Color(0xFF0088FF).copy(alpha = 0.22f) else Color(0xFF00B4FF).copy(alpha = 0.38f)
        drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color.Transparent, glowColor, Color.Transparent),
                startX = centerX - w * 0.16f,
                endX = centerX + w * 0.16f
            )
        )

        val railColor = if (isDay) Color(0xFF0077CC) else Color(0xFF00C8FF)
        drawLine(railColor, Offset(centerX - 18f, horizonY), Offset(0f, h * 0.34f), strokeWidth = 4.dp.toPx())
        drawLine(railColor.copy(alpha = 0.7f), Offset(centerX - 18f, horizonY + 8f), Offset(0f, h * 0.50f), strokeWidth = 2.5.dp.toPx())
        drawLine(railColor, Offset(centerX + 18f, horizonY), Offset(w, h * 0.34f), strokeWidth = 4.dp.toPx())
        drawLine(railColor.copy(alpha = 0.7f), Offset(centerX + 18f, horizonY + 8f), Offset(w, h * 0.50f), strokeWidth = 2.5.dp.toPx())

        val lightCount = 9
        for (i in 0 until lightCount) {
            val tRaw = (i.toFloat() / lightCount + roadOffset) % 1f
            val t = tRaw * tRaw
            val y = horizonY + t * h * 0.44f
            val leftX = (centerX - 18f) * (1f - t)
            val rightX = (centerX + 18f) + (w - (centerX + 18f)) * t
            val lampW = (3f + 16f * t).dp.toPx()
            val lampH = (1.5f + 4.5f * t).dp.toPx()

            val lampColor = if (isDay) Color(0xFF0095FF) else Color(0xFFD6F7FF)
            drawRoundRect(
                color = lampColor,
                topLeft = Offset(leftX - lampW / 2f, y),
                size = Size(lampW, lampH),
                cornerRadius = CornerRadius(4f, 4f)
            )
            drawRoundRect(
                color = lampColor,
                topLeft = Offset(rightX - lampW / 2f, y),
                size = Size(lampW, lampH),
                cornerRadius = CornerRadius(4f, 4f)
            )
        }

        val laneColor = if (isDay) Color(0xFF0084E8) else Color(0xFF38D4FF)
        val dashCount = 7
        for (i in 0 until dashCount) {
            val tStartRaw = (i.toFloat() / dashCount + roadOffset) % 1f
            val tEndRaw = (tStartRaw + 0.07f).coerceAtMost(1f)
            val t1 = tStartRaw * tStartRaw
            val t2 = tEndRaw * tEndRaw

            val y1 = horizonY + t1 * h
            val y2 = horizonY + t2 * h

            val leftX1 = centerX - (12f + t1 * w * 0.24f)
            val leftX2 = centerX - (12f + t2 * w * 0.24f)
            val rightX1 = centerX + (12f + t1 * w * 0.24f)
            val rightX2 = centerX + (12f + t2 * w * 0.24f)

            val strokeW = (2f + t1 * 7f).dp.toPx()
            drawLine(color = laneColor, start = Offset(leftX1, y1), end = Offset(leftX2, y2), strokeWidth = strokeW, cap = StrokeCap.Round)
            drawLine(color = laneColor, start = Offset(rightX1, y1), end = Offset(rightX2, y2), strokeWidth = strokeW, cap = StrokeCap.Round)
        }
    }
}

@Composable
fun GradientSpeedometer240(
    speed: Float,
    displayedSpeedInt: Int,
    maxSpeed: Float = 240f,
    isDay: Boolean,
    isTestDriving: Boolean,
    onClickSpeedometer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progress = (speed / maxSpeed).coerceIn(0f, 1f)
    val startAngle = 135f
    val maxSweep = 270f
    val currentSweep = progress * maxSweep

    val mainTextColor = if (isDay) Color(0xFF161A20) else Color.White
    val subTextColor = if (isDay) Color(0xFF5D6673) else Color(0xFFAAB4C2)
    val ringColor = if (isDay) Color(0xFF0077E6) else Color(0xFF2EE6FF)
    val trackColor = if (isDay) Color.Black.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.14f)

    Box(
        modifier = modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null
        ) { onClickSpeedometer() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f - 14.dp.toPx()
            val center = Offset(size.width / 2f, size.height / 2f)
            val arcTopLeft = Offset(center.x - radius, center.y - radius)
            val arcSize = Size(radius * 2f, radius * 2f)

            drawArc(
                color = trackColor,
                startAngle = startAngle,
                sweepAngle = maxSweep,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            )

            if (currentSweep > 0.5f) {
                val sweepFrac = (currentSweep / 360f).coerceIn(0.01f, 0.76f)
                rotate(degrees = startAngle, pivot = center) {
                    drawArc(
                        brush = Brush.sweepGradient(
                            0.0f to ringColor.copy(alpha = 0.25f),
                            sweepFrac to ringColor,
                            (sweepFrac + 0.005f).coerceAtMost(1f) to Color.Transparent,
                            center = center
                        ),
                        startAngle = 0f,
                        sweepAngle = currentSweep,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = 5.5.dp.toPx(), cap = StrokeCap.Round)
                    )

                    val endRad = Math.toRadians(currentSweep.toDouble())
                    val innerR = radius * 0.62f
                    val pStart = Offset(
                        center.x + (cos(endRad) * innerR).toFloat(),
                        center.y + (sin(endRad) * innerR).toFloat()
                    )
                    val pEnd = Offset(
                        center.x + (cos(endRad) * radius).toFloat(),
                        center.y + (sin(endRad) * radius).toFloat()
                    )
                    drawLine(
                        color = if (isDay) Color(0xFF0055CC) else Color.White,
                        start = pStart,
                        end = pEnd,
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            val tickPaint = Paint().apply {
                color = if (isDay) android.graphics.Color.parseColor("#0055AA") else android.graphics.Color.parseColor("#B8F3FF")
                textSize = 10.sp.toPx()
                textAlign = Paint.Align.CENTER
                isAntiAlias = true
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }

            for (v in 0..240 step 10) {
                val isMajor = v % 20 == 0
                val angleDeg = startAngle + (v / maxSpeed) * maxSweep
                val rad = Math.toRadians(angleDeg.toDouble())

                val outerR = radius - 3.dp.toPx()
                val innerR = outerR - if (isMajor) 9.dp.toPx() else 4.5.dp.toPx()

                val tickCol = if (v <= speed) ringColor else trackColor.copy(alpha = 0.55f)
                drawLine(
                    color = tickCol,
                    start = Offset(center.x + (cos(rad) * innerR).toFloat(), center.y + (sin(rad) * innerR).toFloat()),
                    end = Offset(center.x + (cos(rad) * outerR).toFloat(), center.y + (sin(rad) * outerR).toFloat()),
                    strokeWidth = if (isMajor) 2.dp.toPx() else 1.2.dp.toPx()
                )

                if (isMajor) {
                    val labelR = radius - 21.dp.toPx()
                    val lx = center.x + (cos(rad) * labelR).toFloat()
                    val ly = center.y + (sin(rad) * labelR).toFloat() + 3.5.dp.toPx()
                    drawContext.canvas.nativeCanvas.drawText(v.toString(), lx, ly, tickPaint)
                }
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = if (displayedSpeedInt == 0) "N" else "D",
                color = mainTextColor,
                fontSize = 28.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.SansSerif
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (isDay) "Day Mode" else "Night Mode",
                color = subTextColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.SansSerif
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "$displayedSpeedInt",
                color = mainTextColor,
                fontSize = 64.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.SansSerif,
                letterSpacing = (-2).sp
            )
            Text(
                text = if (isTestDriving) "TEST" else "km/h",
                color = if (isTestDriving) Color(0xFF00C853) else subTextColor,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.SansSerif
            )
        }
    }
}

@Composable
fun CircularTripGauge(
    distanceKm: Float,
    driveTimeSec: Float,
    isDay: Boolean,
    onResetTrip: () -> Unit,
    modifier: Modifier = Modifier
) {
    val mainTextColor = if (isDay) Color(0xFF161A20) else Color.White
    val subTextColor = if (isDay) Color(0xFF475569) else Color(0xFFAAB4C2)
    val accentColor = if (isDay) Color(0xFF0077E6) else Color(0xFF00D4FF)
    val trackColor = if (isDay) Color.Black.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.14f)
    val badgeBgColor = if (isDay) Color(0xF2FFFFFF) else Color(0xCC06101E)
    val badgeBorderColor = if (isDay) Color(0x440077E6) else Color(0x4422D3EE)

    val tripProgress = ((distanceKm % 100f) / 100f).coerceIn(0f, 1f)

    Box(
        modifier = modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null
        ) { onResetTrip() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f - 14.dp.toPx()
            val center = Offset(size.width / 2f, size.height / 2f)
            val arcTopLeft = Offset(center.x - radius, center.y - radius)
            val arcSize = Size(radius * 2f, radius * 2f)

            drawArc(
                color = trackColor,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            )

            drawArc(
                color = accentColor,
                startAngle = 135f,
                sweepAngle = 270f * tripProgress,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 20.dp)
        ) {
            Text(
                text = "TRIP A",
                color = accentColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = String.format(Locale.US, "%.1f", distanceKm),
                color = mainTextColor,
                fontSize = 42.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.SansSerif
            )
            Text(
                text = "km",
                color = subTextColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(6.dp))

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .background(badgeBgColor, RoundedCornerShape(12.dp))
                    .border(1.dp, badgeBorderColor, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(
                    text = formatDriveTime(driveTimeSec),
                    color = accentColor,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "(터치하여 초기화)",
                    color = subTextColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
fun WeatherPrecipitationOverlay(
    weather: WeatherType,
    isDay: Boolean,
    elapsedSec: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height

        if (weather == WeatherType.RAIN) {
            val dropCount = 58
            val rainColor = if (isDay) Color(0xFF0284C7) else Color(0xFF93C5FD)
            for (i in 0 until dropCount) {
                val seed = i * 97.31f
                val fallSpeed = 0.72f + (i % 5) * 0.12f
                val progress = ((elapsedSec * fallSpeed) + (seed % 1f)) % 1f
                val x = ((seed * 13.7f) % w) - progress * 24f
                val y = progress * h
                val len = 14f + (i % 4) * 5f
                val slant = 5f

                drawLine(
                    color = rainColor.copy(alpha = 0.32f + (i % 3) * 0.12f),
                    start = Offset(x, y),
                    end = Offset(x - slant, y + len),
                    strokeWidth = 1.4.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        } else if (weather == WeatherType.SNOW) {
            val flakeCount = 45
            val snowColor = if (isDay) Color(0xFFCBD5E1) else Color.White
            for (i in 0 until flakeCount) {
                val seed = i * 61.17f
                val fallSpeed = 0.14f + (i % 4) * 0.04f
                val progress = ((elapsedSec * fallSpeed) + (seed % 1f)) % 1f
                val sway = sin(elapsedSec * 2f + i) * 18f
                val x = ((seed * 19.3f) % w) + sway
                val y = progress * h
                val r = (1.8f + (i % 3) * 1.1f).dp.toPx()

                drawCircle(
                    color = snowColor.copy(alpha = 0.55f + (i % 3) * 0.15f),
                    center = Offset(x, y),
                    radius = r
                )
            }
        }
    }
}

// ==========================================
// 4. 테마3 (MAP_SPLIT) 전용 컴포넌트
// ==========================================
@Composable
fun MapSplitCenterRoadAndRadar(
    roadOffset: Float,
    elapsedSec: Float,
    isDay: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val horizonY = h * 0.22f
        val centerX = w / 2f

        val primaryAccent = if (isDay) Color(0xFF0284C7) else Color(0xFF22D3EE)
        val laneAccent = if (isDay) Color(0xFF0369A1) else Color(0xFF38BDF8)

        drawOval(
            brush = Brush.radialGradient(
                colors = listOf(
                    primaryAccent.copy(alpha = if (isDay) 0.14f else 0.18f),
                    Color(0xFF0284C7).copy(alpha = 0.05f),
                    Color.Transparent
                ),
                center = Offset(centerX, horizonY + h * 0.12f),
                radius = w * 0.52f
            ),
            topLeft = Offset(0f, horizonY - h * 0.10f),
            size = Size(w, h * 0.45f)
        )

        val railBrush = Brush.verticalGradient(
            colors = listOf(
                Color.Transparent,
                primaryAccent.copy(alpha = if (isDay) 0.48f else 0.55f),
                primaryAccent.copy(alpha = 0.18f)
            ),
            startY = horizonY,
            endY = h
        )
        drawLine(railBrush, Offset(centerX - 18f, horizonY), Offset(w * 0.08f, h), strokeWidth = 2.2.dp.toPx())
        drawLine(railBrush, Offset(centerX + 18f, horizonY), Offset(w * 0.92f, h), strokeWidth = 2.2.dp.toPx())

        val dashCount = 6
        for (i in 0 until dashCount) {
            val tStartRaw = (i.toFloat() / dashCount + roadOffset) % 1f
            val tEndRaw = (tStartRaw + 0.075f).coerceAtMost(1f)
            val t1 = tStartRaw * tStartRaw
            val t2 = tEndRaw * tEndRaw

            val y1 = horizonY + t1 * (h - horizonY)
            val y2 = horizonY + t2 * (h - horizonY)
            val leftX1 = centerX - (10f + t1 * w * 0.19f)
            val leftX2 = centerX - (10f + t2 * w * 0.19f)
            val rightX1 = centerX + (10f + t1 * w * 0.19f)
            val rightX2 = centerX + (10f + t2 * w * 0.19f)

            val alpha = (t1 * 0.85f).coerceIn(0.08f, 0.78f)
            val strokeW = (1.5f + t1 * 3.8f).dp.toPx()
            drawLine(
                color = laneAccent.copy(alpha = alpha),
                start = Offset(leftX1, y1),
                end = Offset(leftX2, y2),
                strokeWidth = strokeW,
                cap = StrokeCap.Round
            )
            drawLine(
                color = laneAccent.copy(alpha = alpha),
                start = Offset(rightX1, y1),
                end = Offset(rightX2, y2),
                strokeWidth = strokeW,
                cap = StrokeCap.Round
            )
        }

        val carCenter = Offset(centerX, h - 78.dp.toPx())
        val pulsePhase = (elapsedSec * 0.65f) % 1f
        for (ring in 0..2) {
            val p = (pulsePhase + ring / 3f) % 1f
            val r = (46.dp.toPx() + p * 66.dp.toPx())
            val alpha = ((1f - p) * (if (isDay) 0.36f else 0.42f)).coerceIn(0f, 0.42f)

            drawArc(
                color = primaryAccent.copy(alpha = alpha),
                startAngle = 152f,
                sweepAngle = 56f,
                useCenter = false,
                topLeft = Offset(carCenter.x - r, carCenter.y - r * 0.55f),
                size = Size(r * 2f, r * 1.10f),
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
            )
            drawArc(
                color = primaryAccent.copy(alpha = alpha),
                startAngle = -28f,
                sweepAngle = 56f,
                useCenter = false,
                topLeft = Offset(carCenter.x - r, carCenter.y - r * 0.55f),
                size = Size(r * 2f, r * 1.10f),
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
            )
        }
    }
}

@Composable
fun MapCarLocationMarker(
    isDay: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f

        val accent = if (isDay) Color(0xFF0284C7) else Color(0xFF22D3EE)
        val bodyColor = if (isDay) Color(0xFF1E293B) else Color(0xFFE2E8F0)
        val glassColor = if (isDay) Color(0xFF64748B) else Color(0xFF0F172A)

        val beamPath = Path().apply {
            moveTo(cx - w * 0.14f, cy - h * 0.24f)
            lineTo(cx - w * 0.34f, 0f)
            lineTo(cx + w * 0.34f, 0f)
            lineTo(cx + w * 0.14f, cy - h * 0.24f)
            close()
        }
        drawPath(
            path = beamPath,
            brush = Brush.verticalGradient(
                colors = listOf(Color.Transparent, accent.copy(alpha = if (isDay) 0.32f else 0.42f)),
                startY = 0f,
                endY = cy - h * 0.18f
            )
        )

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(accent.copy(alpha = if (isDay) 0.32f else 0.45f), Color.Transparent),
                center = Offset(cx, cy + h * 0.04f),
                radius = w * 0.44f
            ),
            radius = w * 0.44f,
            center = Offset(cx, cy + h * 0.04f)
        )

        val bodyW = w * 0.34f
        val bodyH = h * 0.56f
        val bodyLeft = cx - bodyW / 2f
        val bodyTop = cy - bodyH / 2f + h * 0.04f

        drawRoundRect(
            color = bodyColor,
            topLeft = Offset(bodyLeft, bodyTop),
            size = Size(bodyW, bodyH),
            cornerRadius = CornerRadius(bodyW * 0.42f, bodyW * 0.42f)
        )

        drawRoundRect(
            color = accent,
            topLeft = Offset(bodyLeft, bodyTop),
            size = Size(bodyW, bodyH),
            cornerRadius = CornerRadius(bodyW * 0.42f, bodyW * 0.42f),
            style = Stroke(width = 1.4.dp.toPx())
        )

        val glassW = bodyW * 0.72f
        val glassH = bodyH * 0.52f
        drawRoundRect(
            color = glassColor,
            topLeft = Offset(cx - glassW / 2f, bodyTop + bodyH * 0.22f),
            size = Size(glassW, glassH),
            cornerRadius = CornerRadius(glassW * 0.35f, glassW * 0.35f)
        )

        drawCircle(
            color = if (isDay) Color(0xFF38BDF8) else Color(0xFF67E8F9),
            radius = 1.8.dp.toPx(),
            center = Offset(bodyLeft + bodyW * 0.22f, bodyTop + bodyH * 0.08f)
        )
        drawCircle(
            color = if (isDay) Color(0xFF38BDF8) else Color(0xFF67E8F9),
            radius = 1.8.dp.toPx(),
            center = Offset(bodyLeft + bodyW * 0.78f, bodyTop + bodyH * 0.08f)
        )

        drawLine(
            color = Color(0xFFFF3B5C),
            start = Offset(bodyLeft + bodyW * 0.18f, bodyTop + bodyH * 0.93f),
            end = Offset(bodyLeft + bodyW * 0.82f, bodyTop + bodyH * 0.93f),
            strokeWidth = 2.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

@Composable
fun MapLibreMapView(
    lat: Double,
    lng: Double,
    bearing: Double = 0.0,
    isDay: Boolean = false,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val styleUrl = if (isDay) {
        "https://basemaps.cartocdn.com/gl/voyager-gl-style/style.json"
    } else {
        "https://basemaps.cartocdn.com/gl/dark-matter-gl-style/style.json"
    }

    val mapView = remember {
        MapLibre.getInstance(context)
        MapView(context).apply {
            onCreate(Bundle())
            getMapAsync { map ->
                map.setStyle(Style.Builder().fromUri(styleUrl))
                map.cameraPosition = CameraPosition.Builder()
                    .target(LatLng(lat, lng))
                    .zoom(15.0)
                    .tilt(35.0)
                    .bearing(bearing)
                    .build()
            }
        }
    }

    LaunchedEffect(styleUrl) {
        mapView.getMapAsync { map ->
            map.setStyle(Style.Builder().fromUri(styleUrl))
        }
    }

    LaunchedEffect(lat, lng, bearing) {
        mapView.getMapAsync { map ->
            map.cameraPosition = CameraPosition.Builder()
                .target(LatLng(lat, lng))
                .zoom(15.0)
                .tilt(35.0)
                .bearing(bearing)
                .build()
        }
    }

    DisposableEffect(mapView) {
        mapView.onStart()
        mapView.onResume()
        onDispose {
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)
}

// ==========================================
// 5. 테마4 (CHERRY_BLOSSOM) 전용 컴포넌트
// ==========================================
@Composable
fun CherryBlossomSkyBackground(
    weather: WeatherType,
    isDay: Boolean,
    elapsedSec: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height

        val skyColors = if (isDay) {
            when (weather) {
                WeatherType.CLEAR -> listOf(Color(0xFF93C5FD), Color(0xFFFBCFE8), Color(0xFFFFF5F8))
                WeatherType.CLOUDY -> listOf(Color(0xFF94A3B8), Color(0xFFE2D5E0), Color(0xFFFCE7F3))
                WeatherType.RAIN -> listOf(Color(0xFF64748B), Color(0xFF9E8FA0), Color(0xFFE5D4E0))
                WeatherType.SNOW -> listOf(Color(0xFFCBD5E1), Color(0xFFF3E8EE), Color(0xFFFFF5F8))
            }
        } else {
            when (weather) {
                WeatherType.CLEAR -> listOf(Color(0xFF070514), Color(0xFF1A0F2E), Color(0xFF2B143D))
                else -> listOf(Color(0xFF0B0917), Color(0xFF1C1329), Color(0xFF2A1936))
            }
        }
        drawRect(brush = Brush.verticalGradient(skyColors))

        if (isDay) {
            val sunCenter = Offset(w * 0.64f, h * 0.24f)
            val pulse = 1f + sin(elapsedSec * 1.2f) * 0.03f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFFFFF7ED).copy(alpha = 0.88f),
                        Color(0xFFFBCFE8).copy(alpha = 0.42f),
                        Color.Transparent
                    ),
                    center = sunCenter,
                    radius = h * 0.36f * pulse
                ),
                center = sunCenter,
                radius = h * 0.36f * pulse
            )
            drawCircle(color = Color(0xFFFFFBF0), center = sunCenter, radius = h * 0.056f)

            val drift = (elapsedSec * 11f) % (w + 320f)
            val shift1 = drift - 160f
            val shift2 = ((drift + (w + 320f) * 0.48f) % (w + 320f)) - 160f
            drawVolumetricCumulus(
                shift1, h * 0.25f, 0.90f,
                Color(0xFFE9C9D8).copy(alpha = 0.55f),
                Color(0xFFFFF7FA).copy(alpha = 0.92f),
                Color.White
            )
            drawVolumetricCumulus(
                shift2, h * 0.17f, 0.78f,
                Color(0xFFE9C9D8).copy(alpha = 0.50f),
                Color(0xFFFFF7FA).copy(alpha = 0.90f),
                Color.White
            )
        } else {
            for (i in 0 until 28) {
                val sx = ((i * 167.3f) % 0.94f + 0.03f) * w
                val sy = ((i * 83.7f) % 0.46f + 0.04f) * h
                val twinkle = 0.35f + 0.65f * ((sin(elapsedSec * (1.4f + (i % 4) * 0.6f) + i) + 1f) * 0.5f)
                drawCircle(
                    color = Color(0xFFFCE7F3).copy(alpha = twinkle),
                    center = Offset(sx, sy),
                    radius = (0.9f + (i % 3) * 0.45f).dp.toPx()
                )
            }
            val moonCenter = Offset(w * 0.65f, h * 0.22f)
            val moonR = h * 0.056f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFFF9A8D4).copy(alpha = 0.32f), Color.Transparent),
                    center = moonCenter,
                    radius = moonR * 3.8f
                ),
                center = moonCenter,
                radius = moonR * 3.8f
            )
            drawCircle(color = Color(0xFFFFF5F8), center = moonCenter, radius = moonR)
        }
    }
}

@Composable
fun CherryBlossomHighwayRoadCanvas(
    roadOffset: Float,
    elapsedSec: Float,
    isDay: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val horizonY = h * 0.14f
        val centerX = w / 2f

        val roadTop = if (isDay) Color(0xFFEBD8E2) else Color(0xFF140B24)
        val roadBottom = if (isDay) Color(0xFFFDF2F8) else Color(0xFF261238)
        drawRect(brush = Brush.verticalGradient(listOf(roadTop, roadBottom)))

        val glowColor = if (isDay) Color(0xFFEC4899).copy(alpha = 0.14f) else Color(0xFFF472B6).copy(alpha = 0.24f)
        drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color.Transparent, glowColor, Color.Transparent),
                startX = centerX - w * 0.18f,
                endX = centerX + w * 0.18f
            )
        )

        val railColor = if (isDay) Color(0xFFDB2777).copy(alpha = 0.72f) else Color(0xFFF472B6)
        drawLine(railColor, Offset(centerX - 18f, horizonY), Offset(w * 0.12f, h), strokeWidth = 3.2.dp.toPx())
        drawLine(railColor, Offset(centerX + 18f, horizonY), Offset(w * 0.88f, h), strokeWidth = 3.2.dp.toPx())

        val laneColor = if (isDay) Color(0xFFEC4899).copy(alpha = 0.80f) else Color(0xFFFBCFE8)
        val dashCount = 7
        for (i in 0 until dashCount) {
            val tStartRaw = (i.toFloat() / dashCount + roadOffset) % 1f
            val tEndRaw = (tStartRaw + 0.07f).coerceAtMost(1f)
            val t1 = tStartRaw * tStartRaw
            val t2 = tEndRaw * tEndRaw

            val y1 = horizonY + t1 * (h - horizonY)
            val y2 = horizonY + t2 * (h - horizonY)

            val leftX1 = centerX - (12f + t1 * w * 0.20f)
            val leftX2 = centerX - (12f + t2 * w * 0.20f)
            val rightX1 = centerX + (12f + t1 * w * 0.20f)
            val rightX2 = centerX + (12f + t2 * w * 0.20f)

            val strokeW = (2f + t1 * 5.5f).dp.toPx()
            drawLine(color = laneColor, start = Offset(leftX1, y1), end = Offset(leftX2, y2), strokeWidth = strokeW, cap = StrokeCap.Round)
            drawLine(color = laneColor, start = Offset(rightX1, y1), end = Offset(rightX2, y2), strokeWidth = strokeW, cap = StrokeCap.Round)
        }

        // 도로 위 떨어진 꽃잎 포인트
        val roadPetalCount = 14
        for (i in 0 until roadPetalCount) {
            val rawT = (i.toFloat() / roadPetalCount + roadOffset) % 1f
            val p = rawT * rawT
            if (p < 0.05f) continue

            val py = horizonY + (h - horizonY) * p
            val side = if (i % 2 == 0) -1f else 1f
            val laneSpread = ((i * 37) % 100) / 100f
            val px = centerX + side * (16f + p * w * (0.08f + laneSpread * 0.26f))
            val r = (1.5f + p * 3.5f).dp.toPx()
            drawOval(
                color = if (i % 3 == 0) Color(0xFFF9A8D4).copy(alpha = 0.75f) else Color(0xFFFBCFE8).copy(alpha = 0.65f),
                topLeft = Offset(px - r, py - r * 0.5f),
                size = Size(r * 2f, r)
            )
        }

        // 양옆 벚꽃 가로수길
        val sway = sin(elapsedSec * 1.8f) * 3.5f
        val treeCount = 5
        for (i in 0 until treeCount) {
            val rawT = (i.toFloat() / treeCount + roadOffset) % 1f
            val p = rawT * rawT
            if (p < 0.04f) continue

            val treeY = horizonY + (h - horizonY) * p
            val scale = (0.28f + 1.15f * p) * (w / 1280f).coerceIn(0.65f, 1.35f) * 1.95f

            val leftEdgeX = (centerX - 18f) + (w * 0.12f - (centerX - 18f)) * p
            val rightEdgeX = (centerX + 18f) + (w * 0.88f - (centerX + 18f)) * p

            val leftTreeX = leftEdgeX - (44f * scale)
            val rightTreeX = rightEdgeX + (44f * scale)

            drawRoadsideCherryBlossomTree(
                centerX = leftTreeX,
                baseY = treeY,
                scale = scale,
                swayOffset = sway * p,
                isDay = isDay
            )
            drawRoadsideCherryBlossomTree(
                centerX = rightTreeX,
                baseY = treeY,
                scale = scale,
                swayOffset = -sway * p,
                isDay = isDay
            )
        }
    }
}

private fun DrawScope.drawRoadsideCherryBlossomTree(
    centerX: Float,
    baseY: Float,
    scale: Float,
    swayOffset: Float,
    isDay: Boolean
) {
    val trunkW = 8.5f * scale
    val trunkH = 34f * scale
    val trunkColor = if (isDay) Color(0xFF5D3A3A) else Color(0xFF331B29)

    if (!isDay) {
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFFF472B6).copy(alpha = 0.28f), Color.Transparent),
                center = Offset(centerX, baseY - trunkH * 0.9f),
                radius = 44f * scale
            ),
            radius = 44f * scale,
            center = Offset(centerX, baseY - trunkH * 0.9f)
        )
    }

    drawRect(
        color = trunkColor,
        topLeft = Offset(centerX - trunkW / 2f, baseY - trunkH),
        size = Size(trunkW, trunkH)
    )
    drawLine(
        color = trunkColor,
        start = Offset(centerX, baseY - trunkH * 0.72f),
        end = Offset(centerX - 16f * scale, baseY - trunkH * 1.15f),
        strokeWidth = 3.5f * scale,
        cap = StrokeCap.Round
    )
    drawLine(
        color = trunkColor,
        start = Offset(centerX, baseY - trunkH * 0.78f),
        end = Offset(centerX + 16f * scale, baseY - trunkH * 1.18f),
        strokeWidth = 3.5f * scale,
        cap = StrokeCap.Round
    )

    val crownY = baseY - trunkH - 12f * scale
    val deepPink = if (isDay) Color(0xFFF472B6) else Color(0xFFDB2777)
    val midPink = if (isDay) Color(0xFFF9A8D4) else Color(0xFFF472B6)
    val lightPink = if (isDay) Color(0xFFFCE7F3) else Color(0xFFFBCFE8)

    val clusters = listOf(
        Triple(-22f, 4f, 18f) to deepPink,
        Triple(22f, 4f, 18f) to deepPink,
        Triple(0f, 8f, 20f) to deepPink,
        Triple(-14f, -8f, 19f) to midPink,
        Triple(14f, -7f, 19f) to midPink,
        Triple(0f, -15f, 21f) to midPink,
        Triple(-8f, -14f, 13f) to lightPink,
        Triple(10f, -11f, 12f) to lightPink,
        Triple(0f, -20f, 11f) to Color(0xFFFFF5F8).copy(alpha = 0.85f)
    )

    clusters.forEach { (pos, col) ->
        val (dx, dy, r) = pos
        drawCircle(
            color = col,
            radius = r * scale,
            center = Offset(centerX + dx * scale + swayOffset, crownY + dy * scale)
        )
    }
}

@Composable
fun CherryBlossomPetalsOverlay(
    elapsedSec: Float,
    speedKmh: Float,
    isDay: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val speedBoost = 1f + (speedKmh / 140f).coerceIn(0f, 1.4f)
        val petalCount = 42

        val palette = if (isDay) {
            listOf(Color(0xFFFBCFE8), Color(0xFFF9A8D4), Color(0xFFF472B6), Color(0xFFFFF1F2))
        } else {
            listOf(Color(0xFFFBCFE8), Color(0xFFF472B6), Color(0xFFF9A8D4), Color(0xFFFCE7F3))
        }

        for (i in 0 until petalCount) {
            val seed = i * 73.19f
            val fallRate = (0.09f + (i % 5) * 0.025f) * speedBoost
            val progressY = ((elapsedSec * fallRate) + (seed % 1f)) % 1f
            val windDrift = (elapsedSec * (28f + (i % 4) * 12f) * speedBoost)
            val swayX = sin(elapsedSec * (1.8f + (i % 3) * 0.5f) + i) * 26f

            val x = (((seed * 23.7f) - windDrift) % (w + 80f) + (w + 80f)) % (w + 80f) - 40f + swayX
            val y = progressY * (h + 40f) - 20f

            val petalW = (5.5f + (i % 4) * 2.2f).dp.toPx()
            val petalH = petalW * 0.58f
            val angle = (elapsedSec * (45f + (i % 5) * 18f) + i * 37f) % 360f
            val petalColor = palette[i % palette.size].copy(alpha = 0.62f + (i % 3) * 0.12f)

            rotate(degrees = angle, pivot = Offset(x, y)) {
                val path = Path().apply {
                    moveTo(x - petalW * 0.5f, y)
                    quadraticBezierTo(x, y - petalH * 0.85f, x + petalW * 0.5f, y)
                    quadraticBezierTo(x, y + petalH * 0.85f, x - petalW * 0.5f, y)
                    close()
                }
                drawPath(path = path, color = petalColor)
            }
        }
    }
}

@Composable
fun CherryBlossomSpeedometer240(
    speed: Float,
    displayedSpeedInt: Int,
    maxSpeed: Float = 240f,
    isDay: Boolean,
    isTestDriving: Boolean,
    onClickSpeedometer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progress = (speed / maxSpeed).coerceIn(0f, 1f)
    val startAngle = 135f
    val maxSweep = 270f
    val currentSweep = progress * maxSweep

    val mainTextColor = if (isDay) Color(0xFF4C0519) else Color(0xFFFFF1F5)
    val subTextColor = if (isDay) Color(0xFF9D174D) else Color(0xFFF9A8D4)
    val ringColor = if (isDay) Color(0xFFDB2777) else Color(0xFFF472B6)
    val ringHighlight = if (isDay) Color(0xFFF472B6) else Color(0xFFFCE7F3)
    val trackColor = if (isDay) Color(0xFFEC4899).copy(alpha = 0.18f) else Color(0xFFFBCFE8).copy(alpha = 0.18f)

    Box(
        modifier = modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null
        ) { onClickSpeedometer() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f - 14.dp.toPx()
            val center = Offset(size.width / 2f, size.height / 2f)
            val arcTopLeft = Offset(center.x - radius, center.y - radius)
            val arcSize = Size(radius * 2f, radius * 2f)

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(ringColor.copy(alpha = if (isDay) 0.10f else 0.18f), Color.Transparent),
                    center = center,
                    radius = radius + 12.dp.toPx()
                ),
                radius = radius + 12.dp.toPx(),
                center = center
            )

            drawArc(
                color = trackColor,
                startAngle = startAngle,
                sweepAngle = maxSweep,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            )

            if (currentSweep > 0.5f) {
                val sweepFrac = (currentSweep / 360f).coerceIn(0.01f, 0.76f)
                rotate(degrees = startAngle, pivot = center) {
                    drawArc(
                        brush = Brush.sweepGradient(
                            0.0f to ringColor.copy(alpha = 0.25f),
                            (sweepFrac * 0.85f) to ringColor,
                            sweepFrac to ringHighlight,
                            (sweepFrac + 0.005f).coerceAtMost(1f) to Color.Transparent,
                            center = center
                        ),
                        startAngle = 0f,
                        sweepAngle = currentSweep,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = 5.5.dp.toPx(), cap = StrokeCap.Round)
                    )

                    val endRad = Math.toRadians(currentSweep.toDouble())
                    val innerR = radius * 0.62f
                    val pStart = Offset(
                        center.x + (cos(endRad) * innerR).toFloat(),
                        center.y + (sin(endRad) * innerR).toFloat()
                    )
                    val pEnd = Offset(
                        center.x + (cos(endRad) * radius).toFloat(),
                        center.y + (sin(endRad) * radius).toFloat()
                    )
                    drawLine(
                        color = if (isDay) Color(0xFFBE185D) else Color(0xFFFFF1F5),
                        start = pStart,
                        end = pEnd,
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            val tickPaint = Paint().apply {
                color = if (isDay) android.graphics.Color.parseColor("#9D174D") else android.graphics.Color.parseColor("#FBCFE8")
                textSize = 10.sp.toPx()
                textAlign = Paint.Align.CENTER
                isAntiAlias = true
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }

            for (v in 0..240 step 10) {
                val isMajor = v % 20 == 0
                val angleDeg = startAngle + (v / maxSpeed) * maxSweep
                val rad = Math.toRadians(angleDeg.toDouble())

                val outerR = radius - 3.dp.toPx()
                val innerR = outerR - if (isMajor) 9.dp.toPx() else 4.5.dp.toPx()

                val tickCol = if (v <= speed) ringColor else trackColor.copy(alpha = 0.65f)
                drawLine(
                    color = tickCol,
                    start = Offset(center.x + (cos(rad) * innerR).toFloat(), center.y + (sin(rad) * innerR).toFloat()),
                    end = Offset(center.x + (cos(rad) * outerR).toFloat(), center.y + (sin(rad) * outerR).toFloat()),
                    strokeWidth = if (isMajor) 2.dp.toPx() else 1.2.dp.toPx()
                )

                if (isMajor) {
                    val labelR = radius - 21.dp.toPx()
                    val lx = center.x + (cos(rad) * labelR).toFloat()
                    val ly = center.y + (sin(rad) * labelR).toFloat() + 3.5.dp.toPx()
                    drawContext.canvas.nativeCanvas.drawText(v.toString(), lx, ly, tickPaint)
                }
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = if (displayedSpeedInt == 0) "N" else "D",
                color = mainTextColor,
                fontSize = 28.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.SansSerif
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (isDay) "Sakura Day" else "Sakura Night",
                color = subTextColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.SansSerif
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "$displayedSpeedInt",
                color = mainTextColor,
                fontSize = 64.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.SansSerif,
                letterSpacing = (-2).sp
            )
            Text(
                text = if (isTestDriving) "TEST" else "km/h",
                color = if (isTestDriving) Color(0xFF00C853) else subTextColor,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.SansSerif
            )
        }
    }
}

@Composable
fun CherryBlossomTripGauge(
    distanceKm: Float,
    driveTimeSec: Float,
    isDay: Boolean,
    onResetTrip: () -> Unit,
    modifier: Modifier = Modifier
) {
    val mainTextColor = if (isDay) Color(0xFF4C0519) else Color(0xFFFFF1F5)
    val subTextColor = if (isDay) Color(0xFF9D174D) else Color(0xFFF9A8D4)
    val accentColor = if (isDay) Color(0xFFDB2777) else Color(0xFFF472B6)
    val trackColor = if (isDay) Color(0xFFEC4899).copy(alpha = 0.18f) else Color(0xFFFBCFE8).copy(alpha = 0.18f)
    val badgeBgColor = if (isDay) Color(0xF2FFF5F8) else Color(0xCC1E1136)
    val badgeBorderColor = if (isDay) Color(0x55EC4899) else Color(0x55F472B6)

    val tripProgress = ((distanceKm % 100f) / 100f).coerceIn(0f, 1f)

    Box(
        modifier = modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null
        ) { onResetTrip() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f - 14.dp.toPx()
            val center = Offset(size.width / 2f, size.height / 2f)
            val arcTopLeft = Offset(center.x - radius, center.y - radius)
            val arcSize = Size(radius * 2f, radius * 2f)

            drawArc(
                color = trackColor,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            )

            drawArc(
                color = accentColor,
                startAngle = 135f,
                sweepAngle = 270f * tripProgress,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 20.dp)
        ) {
            Text(
                text = "TRIP A",
                color = accentColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = String.format(Locale.US, "%.1f", distanceKm),
                color = mainTextColor,
                fontSize = 42.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.SansSerif
            )
            Text(
                text = "km",
                color = subTextColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(6.dp))

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .background(badgeBgColor, RoundedCornerShape(12.dp))
                    .border(1.dp, badgeBorderColor, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(
                    text = formatDriveTime(driveTimeSec),
                    color = accentColor,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "(터치하여 초기화)",
                    color = subTextColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}
