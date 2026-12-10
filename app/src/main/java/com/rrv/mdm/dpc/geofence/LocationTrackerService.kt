package com.rrv.mdm.dpc.geofence

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.*
import com.rrv.mdm.dpc.RrvMdmApplication
import com.rrv.mdm.dpc.data.model.GeofenceZone
import com.rrv.mdm.dpc.util.RrvLog

class LocationTrackerService : Service() {

    companion object {
        private const val TAG = "LocationTrackerService"
        private const val NOTIFICATION_ID = 9001
        private const val CHANNEL_ID = "rrv_mdm_spatial_channel"
        private const val ZONE_REFRESH_MS = 5 * 60_000L
    }

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private var nativeLocationManager: android.location.LocationManager? = null
    private var nativeLocationListener: android.location.LocationListener? = null
    private var lastDispatchedLocation: Location? = null
    private var lastDispatchTimeMs: Long = 0L

    private val transitionEvaluator = GeofenceTransitionEvaluator(
        deadbandMeters = 5.0,
        dwellThresholdMs = 15_000L,
        maxAcceptableAccuracyMeters = 50.0f
    )

    private val zoneRefreshHandler = android.os.Handler(Looper.getMainLooper())
    private val zoneRefresh = object : Runnable {
        override fun run() {
            val apiClient = (applicationContext as RrvMdmApplication).apiClient
            apiClient.renewTokenIfDue()
            apiClient.fetchGeofences()
            zoneRefreshHandler.postDelayed(this, ZONE_REFRESH_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        nativeLocationManager = getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager

        // Ensure DPC permissions are auto-granted if Device Owner
        try {
            val app = applicationContext as? RrvMdmApplication
            app?.deviceManager?.grantDpcRuntimePermissions()
        } catch (_: Exception) {}

        val hasFineLocation = androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasCoarseLocation = androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasLocationPermission = hasFineLocation || hasCoarseLocation

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasLocationPermission) {
                startForeground(
                    NOTIFICATION_ID,
                    buildForegroundNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, buildForegroundNotification())
            }
        } catch (e: Exception) {
            RrvLog.w(TAG, "startForeground typed fallback: ${e.message}")
            try {
                startForeground(NOTIFICATION_ID, buildForegroundNotification())
            } catch (err: Exception) {
                RrvLog.e(TAG, "Failed to start foreground service: ${err.message}", err)
            }
        }

        zoneRefreshHandler.post(zoneRefresh)

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                handleNewLocation(location)
            }
        }

        nativeLocationListener = android.location.LocationListener { location ->
            handleNewLocation(location)
        }

        if (hasLocationPermission) {
            try {
                fusedLocationClient.lastLocation.addOnSuccessListener { loc ->
                    if (loc != null) {
                        RrvLog.geo("Initial GPS fix obtained: ${loc.latitude}, ${loc.longitude}")
                        handleNewLocation(loc)
                    }
                }
            } catch (e: SecurityException) {
                RrvLog.e(TAG, "Location permission missing for initial fused location fetch", e)
            }

            requestLocationUpdates()
        } else {
            RrvLog.w(TAG, "Location permission missing on service creation — deferred GPS listener registration.")
        }
    }

    private fun requestLocationUpdates() {
        // High-frequency 5-meter displacement provider
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2000)
            .setMinUpdateIntervalMillis(1000)
            .setMinUpdateDistanceMeters(5.0f)
            .setMaxUpdateDelayMillis(0)
            .build()

        try {
            fusedLocationClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
            RrvLog.geo("Fused GPS active: 5m displacement threshold, 1s min interval.")
        } catch (e: SecurityException) {
            RrvLog.e(TAG, "Location permission missing for FusedLocationProviderClient", e)
        }

        // Native Android LocationManager dual fallback (GPS_PROVIDER & NETWORK_PROVIDER at 5 meters)
        try {
            nativeLocationManager?.let { lm ->
                nativeLocationListener?.let { listener ->
                    if (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)) {
                        lm.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER, 1000L, 5.0f, listener, Looper.getMainLooper())
                    }
                    if (lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)) {
                        lm.requestLocationUpdates(android.location.LocationManager.NETWORK_PROVIDER, 1000L, 5.0f, listener, Looper.getMainLooper())
                    }
                }
            }
            RrvLog.geo("Hardware GNSS active: 5-meter displacement listener registered.")
        } catch (e: SecurityException) {
            RrvLog.e(TAG, "Location permission missing for native LocationManager", e)
        } catch (e: Exception) {
            RrvLog.w(TAG, "Could not register native LocationManager listener: ${e.message}")
        }
    }

    private fun handleNewLocation(location: Location) {
        if (location.latitude == 0.0 && location.longitude == 0.0) return

        val app = applicationContext as RrvMdmApplication
        val lastLoc = lastDispatchedLocation
        val distanceMoved = if (lastLoc != null) location.distanceTo(lastLoc) else Float.MAX_VALUE
        val timeSinceLastDispatch = System.currentTimeMillis() - lastDispatchTimeMs

        // Trigger dispatch if device moved >= 5 meters OR at least 60 seconds elapsed
        if (lastLoc == null || distanceMoved >= 5.0f || timeSinceLastDispatch >= 60_000L) {
            lastDispatchedLocation = location
            lastDispatchTimeMs = System.currentTimeMillis()

            app.repository.lastLatitude = location.latitude
            app.repository.lastLongitude = location.longitude

            RrvLog.geo("5m GPS Trigger: Displaced ${if (lastLoc == null) "Initial" else "${"%.1f".format(distanceMoved)}m"} -> [Lat: ${location.latitude}, Lng: ${location.longitude}, Acc: ±${"%.1f".format(location.accuracy)}m]")

            val zones = app.repository.getGeofences()
            transitionEvaluator.keepOnly(zones.map { it.id }.toSet())
            if (zones.isNotEmpty()) {
                for (zone in zones) {
                    val event = transitionEvaluator.evaluate(location, zone)
                    when (event) {
                        is GeofenceTransitionEvent.BreachExit ->
                            onCrossing(event.zone, "ON_EXIT", "GEOFENCE_EXIT_BREACH", "Device left zone")
                        is GeofenceTransitionEvent.ValidEntry ->
                            onCrossing(event.zone, "ON_ENTER", "GEOFENCE_ENTER", "Device entered zone")
                        else -> {}
                    }
                }
            }

            val isCompliant = transitionEvaluator.isDeviceCompliant()
            // Publish live telemetry payload to server over MQTT
            app.mqttManager.publishTelemetry(location, isCompliant)
        }
    }

    private fun onCrossing(zone: GeofenceZone, trigger: String, alertType: String, what: String) {
        val app = applicationContext as RrvMdmApplication
        val lock = GeofenceRuleActions.shouldLock(zone, trigger)
        // The alert is assembled as JSON by hand, so keep quotes and control characters out of it.
        val name = zone.name.replace(Regex("[\"\\\\\\p{Cntrl}]"), " ")
        val message = "$what '$name'." + if (lock) " Screen lock requested." else ""
        RrvLog.w(TAG, "GEOFENCE: $message")
        app.mqttManager.publishSecurityAlert(alertType, message)
        if (lock) app.policyManager.lockScreenNow()
    }

    private fun buildForegroundNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "RRV MDM Spatial Security Service",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RRV Zero-Trust Spatial Shield")
            .setContentText("Continuous 5-meter GPS precision tracking active.")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        zoneRefreshHandler.removeCallbacks(zoneRefresh)
        fusedLocationClient.removeLocationUpdates(locationCallback)
        nativeLocationListener?.let { listener ->
            try {
                nativeLocationManager?.removeUpdates(listener)
            } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
