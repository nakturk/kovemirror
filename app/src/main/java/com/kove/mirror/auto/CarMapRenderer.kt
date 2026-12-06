package com.kove.mirror.auto

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.core.content.ContextCompat
import com.kove.mirror.DebugLogger
import com.kove.mirror.MapStateHolder
import org.osmdroid.util.GeoPoint
import kotlin.math.roundToInt

/**
 * Bridges Android Auto's SurfaceCallback to a VirtualDisplay + CarMapPresentation,
 * and supplies independent GPS updates into MapStateHolder even when MapActivity is closed.
 */
class CarMapRenderer(private val carContext: CarContext) : SurfaceCallback, LocationListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: CarMapPresentation? = null
    private var locationManager: LocationManager? = null
    private var lastVisibleArea: Rect? = null
    private var isStarted = false
    private var isSurfaceActive = false
    private var isSessionForeground = false
    private var isLocationRunning = false
    private var lastFixLocation: Location? = null
    private var lastFixElapsedMs: Long = 0L
    private var lastGpsFixElapsedMs: Long = 0L

    fun start() {
        if (isStarted) return
        isStarted = true
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        refreshLocationTracking()
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        isSurfaceActive = false
        isSessionForeground = false
        stopLocationUpdates()
        mainHandler.post {
            releaseDisplayAndPresentation()
        }
    }

    fun onSessionStart() {
        isSessionForeground = true
        refreshLocationTracking()
    }

    fun onSessionStop() {
        isSessionForeground = false
        refreshLocationTracking()
    }

    fun refreshLocationTracking() {
        val shouldTrack = isStarted && (isSurfaceActive || isSessionForeground || MapStateHolder.isNavigating)
        if (shouldTrack && !isLocationRunning) {
            startLocationUpdates()
        } else if (!shouldTrack && isLocationRunning) {
            stopLocationUpdates()
        }
    }

    private val directMapController = object : MapStateHolder.DirectMapController {
        override fun zoomIn(): Boolean {
            val p = presentation ?: return false
            p.zoomIn()
            return true
        }

        override fun zoomOut(): Boolean {
            val p = presentation ?: return false
            p.zoomOut()
            return true
        }

        override fun pan(direction: String): Boolean {
            val p = presentation ?: return false
            p.panByDirection(direction)
            return true
        }

        override fun recenter(): Boolean {
            val p = presentation ?: return false
            p.recenterOnLocation()
            return true
        }

        override fun toggle3dOrLayer(): Boolean {
            val p = presentation ?: return false
            p.cycleMapLayer()
            return true
        }
    }

    fun zoomIn() {
        presentation?.zoomIn()
    }

    fun zoomOut() {
        presentation?.zoomOut()
    }

    fun pan(direction: String) {
        presentation?.panByDirection(direction)
    }

    fun recenterOnLocation() {
        presentation?.recenterOnLocation()
    }

    fun cycleMapLayer() {
        presentation?.cycleMapLayer()
    }

    fun focusPoint(center: GeoPoint, zoom: Double) {
        presentation?.focusPoint(center, zoom)
    }

    // ─── SurfaceCallback ───────────────────────────────────────

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        val surface = surfaceContainer.surface ?: return
        val width = surfaceContainer.width
        val height = surfaceContainer.height
        if (width <= 0 || height <= 0) return

        isSurfaceActive = true
        refreshLocationTracking()

        val dpi = surfaceContainer.dpi.coerceAtLeast(120)
        DebugLogger.info("🚗 [Android Auto] onSurfaceAvailable: ${width}x${height} @ ${dpi}dpi")

        mainHandler.post {
            releaseDisplayAndPresentation()
            try {
                val displayManager = carContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val vd = displayManager.createVirtualDisplay(
                    "KoveAutoVirtualDisplay",
                    width,
                    height,
                    dpi,
                    surface,
                    0
                )
                virtualDisplay = vd
                val display = vd.display ?: return@post
                presentation = CarMapPresentation(carContext, display).apply {
                    show()
                    lastVisibleArea?.let { updateVisibleArea(it) }
                }
                MapStateHolder.carMapController = directMapController
            } catch (e: Exception) {
                DebugLogger.error("❌ [Android Auto] Failed to create VirtualDisplay: ${e.message}")
            }
        }
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        lastVisibleArea = Rect(visibleArea)
        presentation?.updateVisibleArea(visibleArea)
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        if (lastVisibleArea == null) {
            lastVisibleArea = Rect(stableArea)
        }
        presentation?.updateVisibleArea(stableArea)
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        DebugLogger.info("🚗 [Android Auto] onSurfaceDestroyed")
        isSurfaceActive = false
        refreshLocationTracking()
        mainHandler.post {
            releaseDisplayAndPresentation()
        }
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        presentation?.scrollMap(distanceX, distanceY)
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        presentation?.scaleMap(scaleFactor)
    }

    private fun releaseDisplayAndPresentation() {
        if (MapStateHolder.carMapController === directMapController) {
            MapStateHolder.carMapController = null
        }
        try {
            presentation?.dismiss()
        } catch (_: Exception) {}
        presentation = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {}
        virtualDisplay = null
    }

    // ─── Standalone Location Tracking ──────────────────────────

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (isLocationRunning) return

        val hasFine = ContextCompat.checkSelfPermission(
            carContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            carContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            DebugLogger.warning("⚠️ [Android Auto] Location permission not granted")
            return
        }

        val lm = carContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm
        KoveCarAppService.instance?.startLocationForeground()

        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1000L,
                    0f,
                    this,
                    Looper.getMainLooper()
                )
                isLocationRunning = true
            } else if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    10000L,
                    25f,
                    this,
                    Looper.getMainLooper()
                )
                isLocationRunning = true
            }

            if (MapStateHolder.lastLocation == null) {
                val lastKnown = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                lastKnown?.let { publishLocation(it, isInitialLastKnown = true) }
            }
        } catch (e: Exception) {
            DebugLogger.error("❌ [Android Auto] Failed to start location updates: ${e.message}")
        }
    }

    private fun stopLocationUpdates() {
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Exception) {}
        locationManager = null
        isLocationRunning = false
        lastFixLocation = null
        lastFixElapsedMs = 0L
        lastGpsFixElapsedMs = 0L
        KoveCarAppService.instance?.stopLocationForeground()
    }

    override fun onLocationChanged(location: Location) {
        publishLocation(location)
    }

    private fun publishLocation(location: Location, isInitialLastKnown: Boolean = false) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!isInitialLastKnown && location.provider == LocationManager.GPS_PROVIDER) {
            lastGpsFixElapsedMs = nowElapsed
        }
        if (!isInitialLastKnown &&
            location.provider != LocationManager.GPS_PROVIDER &&
            lastGpsFixElapsedMs > 0L &&
            (nowElapsed - lastGpsFixElapsedMs) < 30_000L
        ) {
            return
        }

        val speedKmH = if (isInitialLastKnown) {
            0
        } else if (location.hasSpeed()) {
            val rawSpeedMs = location.speed
            if (rawSpeedMs < 0.4f) 0 else (rawSpeedMs * 3.6f).roundToInt().coerceAtLeast(0)
        } else {
            val prevLoc = lastFixLocation
            val dtSec = (nowElapsed - lastFixElapsedMs) / 1000.0
            if (prevLoc != null && dtSec in 0.5..10.0) {
                val distM = prevLoc.distanceTo(location)
                val jitterFloor = if (location.hasAccuracy()) {
                    (location.accuracy * 0.35f).coerceIn(1.5f, 8f)
                } else {
                    2.0f
                }
                if (distM < jitterFloor) 0 else ((distM / dtSec) * 3.6).roundToInt().coerceIn(0, 300)
            } else {
                0
            }
        }

        if (!isInitialLastKnown) {
            lastFixLocation = location
            lastFixElapsedMs = nowElapsed
        }

        val bearing = if (location.hasBearing() && (isInitialLastKnown || speedKmH >= 3 || location.speed > 0.5f)) {
            location.bearing
        } else {
            -1f
        }
        val altitude = if (location.hasAltitude()) location.altitude else Double.NaN
        val geoPoint = GeoPoint(location.latitude, location.longitude)
        MapStateHolder.updateLocation(geoPoint, bearing, speedKmH, altitude)
    }
}
