package com.rrv.mdm.dpc.network

import com.rrv.mdm.dpc.geofence.GeofenceRuleActions
import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.util.Log
import com.google.gson.Gson
import com.rrv.mdm.dpc.RrvMdmApplication
import com.rrv.mdm.dpc.data.entity.QueuedDeviceEventEntity
import com.rrv.mdm.dpc.util.RrvLog
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * RESTful API Client for initial device enrollment, batch event uploads, and binary APK downloads.
 */
@SuppressLint("HardwareIds", "MissingPermission")
class MdmApiClient(private val context: Context) {

    companion object {
        private const val TAG = "MdmApiClient"
    }

    private val httpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .addHeader("ngrok-skip-browser-warning", "true")
                .build()
            chain.proceed(req)
        }
        .build()

    private val gson = Gson()
    private val app get() = context.applicationContext as RrvMdmApplication
    private val repository get() = app.repository
    private val configProvider get() = app.serverConfigProvider

    fun enrollDevice(serverUrl: String, token: String, callback: (Boolean, String) -> Unit) {
        val cleanServerUrl = serverUrl.trimEnd('/')
        val endpoint = "$cleanServerUrl/api/v1/android/enroll"

        if (com.rrv.mdm.dpc.util.EnrollmentGuards.isCleartextToRemoteHost(cleanServerUrl)) {
            RrvLog.w(TAG, "Refusing to send enrollment token over cleartext HTTP to a non-local host")
            callback(false, "Enrollment requires HTTPS for non-local servers.")
            return
        }

        // AND-021: an unreadable serial is reported as absent; the server stores NULL rather than an invented value.
        val serial = repository.getHardwareSerial()
        val androidId = repository.getAndroidId()
        val imei = repository.getHardwareImei()
        val deviceName = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"

        val payload = mapOf(
            "enrollmentToken" to token,
            "hardware" to mapOf(
                "serialNumber" to serial,
                "androidId" to androidId,
                "deviceName" to deviceName,
                "manufacturer" to android.os.Build.MANUFACTURER,
                "model" to android.os.Build.MODEL,
                "imeiPrimary" to imei,
                "imeiSecondary" to null,
                "macAddress" to null
            ),
            "os" to mapOf(
                "osVersion" to android.os.Build.VERSION.RELEASE,
                "apiLevel" to android.os.Build.VERSION.SDK_INT,
                "buildFingerprint" to android.os.Build.FINGERPRINT,
                "securityPatch" to null
            ),
            "dpc" to mapOf(
                "version" to "1.0.0-PROD",
                "managementMode" to (if ((context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager).isDeviceOwnerApp(context.packageName)) "DEVICE_OWNER" else "PROFILE_OWNER"),
                "isStrongBoxBacked" to false
            ),
            "csrPem" to null
        )

        val body = gson.toJson(payload).toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(endpoint)
            .post(body)
            .build()

        RrvLog.net("Dispatching device enrollment to $endpoint")

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                RrvLog.e(TAG, "Enrollment connection failed to $cleanServerUrl: ${e.message}", e)
                callback(false, e.message ?: "Connection failed to server $cleanServerUrl")
            }

            override fun onResponse(call: Call, response: Response) {
                val respStr = response.body?.string() ?: ""
                RrvLog.net("Enrollment HTTP ${response.code} received from $cleanServerUrl")

                if (response.isSuccessful) {
                    try {
                        val respMap = gson.fromJson(respStr, Map::class.java)
                        val devId = respMap["deviceId"]?.toString()?.takeIf { it.isNotBlank() }
                        if (devId == null) {
                            // A successful enrollment always returns the server's device id; never guess one from the serial.
                            RrvLog.w(TAG, "Enrollment response carried no deviceId")
                            callback(false, "The server accepted enrollment but returned no device id.")
                            return
                        }
                        val jwt = respMap["jwtSessionToken"]?.toString() ?: ""
                        val status = respMap["enrollmentStatus"]?.toString() ?: "ACTIVE"
                        val message = respMap["approvalStatusMessage"]?.toString() ?: "Device enrolled successfully"

                        RrvLog.i(TAG, "Enrollment parsed: deviceId=$devId, status=$status, hasJwt=${jwt.isNotBlank()}")

                        if (status == "PENDING") {
                            repository.deviceId = devId
                            repository.serverUrl = cleanServerUrl
                            repository.enrollmentToken = token
                            callback(false, "Registration Pending: $message")
                            return
                        }

                        repository.isEnrolled = true
                        repository.serverUrl = cleanServerUrl
                        repository.enrollmentToken = token
                        repository.deviceId = devId
                        repository.deviceJwt = jwt

                        // Parse Dynamic Server Configuration returned by Server
                        val serverConfigMap = (respMap["serverConfig"] as? Map<*, *>)?.takeIf { cfg ->
                            val cfgUrl = cfg["apiBaseUrl"]?.toString().orEmpty()
                            val trusted = com.rrv.mdm.dpc.util.EnrollmentGuards.isServerConfigTrusted(cleanServerUrl, cfgUrl)
                            if (!trusted) {
                                RrvLog.w(TAG, "Ignoring server-supplied config naming a different host over a non-HTTPS enrollment; keeping enrollment host ${com.rrv.mdm.dpc.util.EnrollmentGuards.hostOf(cleanServerUrl)}")
                            }
                            trusted
                        }
                        if (serverConfigMap != null) {
                            try {
                                val configJson = gson.toJson(serverConfigMap)
                                var serverConfig = gson.fromJson(configJson, com.rrv.mdm.dpc.data.config.ServerConfiguration::class.java)
                                // If backend returned localhost/127.0.0.1 but device connected via remote/ngrok cleanServerUrl,
                                // retain cleanServerUrl so device doesn't lose connectivity
                                if ((serverConfig.apiBaseUrl.contains("localhost") || serverConfig.apiBaseUrl.contains("127.0.0.1")) &&
                                    !cleanServerUrl.contains("localhost") && !cleanServerUrl.contains("127.0.0.1")) {
                                    val strippedUrl = cleanServerUrl.removeSuffix("/api/v1")
                                    serverConfig = serverConfig.copy(apiBaseUrl = strippedUrl)
                                } else {
                                    serverConfig = serverConfig.copy(apiBaseUrl = serverConfig.apiBaseUrl.trimEnd('/').removeSuffix("/api/v1"))
                                }
                                configProvider.applyServerConfiguration(serverConfig, testConnectivity = false)
                                repository.serverUrl = serverConfig.apiBaseUrl.trimEnd('/').removeSuffix("/api/v1")
                                repository.mqttBrokerHost = serverConfig.mqtt.host
                                repository.mqttPort = serverConfig.mqtt.port
                                RrvLog.i(TAG, "Dynamic server configuration applied: baseUrl=${serverConfig.apiBaseUrl}, broker=${serverConfig.mqtt.serverUri}")
                            } catch (ce: Exception) {
                                RrvLog.w(TAG, "Could not deserialize serverConfig directly: ${ce.message}")
                            }
                        } else {
                            // Synthesize dynamic server config from enrollment URL
                            try {
                                val sanitizedBase = cleanServerUrl.removeSuffix("/api/v1")
                                val uri = java.net.URI(sanitizedBase)
                                val host = uri.host ?: "127.0.0.1"
                                val isHttps = uri.scheme?.equals("https", ignoreCase = true) == true
                                val mqttPort = if (isHttps) 8883 else 1883
                                val dynamicConfig = com.rrv.mdm.dpc.data.config.ServerConfiguration(
                                    apiBaseUrl = sanitizedBase,
                                    mqtt = com.rrv.mdm.dpc.data.config.MqttConfiguration(
                                        host = host,
                                        port = mqttPort,
                                        tls = isHttps
                                    ),
                                    environment = if (isHttps) "PRODUCTION" else "DEVELOPMENT",
                                    configurationVersion = 1
                                )
                                configProvider.applyServerConfiguration(dynamicConfig, testConnectivity = false)
                                repository.serverUrl = sanitizedBase
                                repository.mqttBrokerHost = host
                                repository.mqttPort = mqttPort
                                RrvLog.i(TAG, "Synthesized dynamic server configuration: baseUrl=$cleanServerUrl, broker=$host:$mqttPort")
                            } catch (ue: Exception) {
                                RrvLog.e(TAG, "Error synthesizing fallback server config", ue)
                            }
                        }

                        // 1. Automatically fetch full canonical policy profile via dedicated endpoint
                        val policyHash = respMap["policyHash"]?.toString()
                        RrvLog.i(TAG, "Fetching canonical policy profile for device: deviceId=$devId")
                        fetchAndApplyPolicy(devId, currentHash = null) { policySuccess ->
                            RrvLog.i(TAG, "Initial enrollment policy fetch result: success=$policySuccess")
                        }

                        callback(true, "Device enrolled successfully")
                    } catch (e: Exception) {
                        RrvLog.e(TAG, "Error parsing enrollment response", e)
                        callback(true, "Enrolled with warning: ${e.message}")
                    }
                } else {
                    RrvLog.e(TAG, "Server rejected enrollment: status=${response.code}, response=$respStr")
                    callback(false, "Server rejected enrollment: HTTP ${response.code} ($respStr)")
                }
            }
        })
    }

    fun uploadEvents(events: List<QueuedDeviceEventEntity>, callback: (Boolean, Int) -> Unit) {
        val serverUrl = configProvider.getApiBaseUrl() ?: repository.serverUrl.takeIf { it.isNotBlank() } ?: return callback(false, 0)
        val devId = repository.deviceId.takeIf { it.isNotBlank() } ?: return callback(false, 0)
        val jwt = repository.deviceJwt

        val endpoint = "${serverUrl.trimEnd('/')}/api/v1/devices/$devId/events"
        val payloadEvents = events.map {
            mapOf(
                "eventType" to it.eventType,
                "severity" to it.severity,
                "tag" to it.tag,
                "source" to it.source,
                "correlationId" to it.correlationId,
                "message" to it.message,
                "metadataJson" to it.metadataJson,
                "timestamp" to java.time.Instant.ofEpochMilli(it.timestamp).toString()
            )
        }

        val body = gson.toJson(mapOf("events" to payloadEvents)).toRequestBody("application/json".toMediaType())
        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(body)

        if (jwt.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $jwt")
        }

        RrvLog.d(TAG, "Uploading queued events: count=${events.size}, endpoint=$endpoint")

        httpClient.newCall(reqBuilder.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                RrvLog.e(TAG, "Failed to upload queued events: endpoint=$endpoint, error=${e.message}", e)
                callback(false, 0)
            }

            override fun onResponse(call: Call, response: Response) {
                val respStr = response.body?.string() ?: ""
                if (response.isSuccessful) {
                    RrvLog.d(TAG, "Events uploaded successfully: status=${response.code}, count=${events.size}")
                    callback(true, events.size)
                } else {
                    RrvLog.w(TAG, "Server rejected events upload: status=${response.code}, response=$respStr")
                    callback(false, 0)
                }
            }
        })
    }

    fun downloadApk(downloadUrl: String, destinationFile: File, callback: (Boolean, File?) -> Unit) {
        val fullUrl = if (downloadUrl.startsWith("http://", ignoreCase = true) || downloadUrl.startsWith("https://", ignoreCase = true)) {
            downloadUrl
        } else {
            val base = (configProvider.getApiBaseUrl() ?: repository.serverUrl).trimEnd('/')
            if (downloadUrl.startsWith("/")) "$base$downloadUrl" else "$base/$downloadUrl"
        }

        val request = Request.Builder().url(fullUrl).build()
        RrvLog.net("Downloading APK from $fullUrl")

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                RrvLog.e(TAG, "Failed to download APK from $fullUrl: ${e.message}", e)
                callback(false, null)
            }

            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val contentLength = response.body?.contentLength() ?: -1L
                val contentType = response.header("Content-Type") ?: "unknown"
                RrvLog.net("APK download response: status=$code, contentType=$contentType, size=$contentLength bytes")

                if (!response.isSuccessful) {
                    RrvLog.e(TAG, "Server returned HTTP $code for APK download at $fullUrl")
                    callback(false, null)
                    return
                }

                try {
                    response.body?.byteStream()?.use { input ->
                        destinationFile.outputStream().use { output ->
                            input.copyTo(output)
                            output.flush()
                        }
                    }
                    RrvLog.i(TAG, "APK saved successfully: path=${destinationFile.absolutePath}, bytes=${destinationFile.length()}")
                    callback(true, destinationFile)
                } catch (e: Exception) {
                    RrvLog.e(TAG, "Error saving APK binary from server", e)
                    callback(false, null)
                } finally {
                    response.close()
                }
            }
        })
    }

    /** Replaces the device token before it expires. Any failure keeps the current one. */
    fun renewTokenIfDue() {
        val jwt = repository.deviceJwt
        if (!repository.isEnrolled || !DeviceTokenExpiry.needsRenewal(jwt, System.currentTimeMillis() / 1000)) return
        val serverUrl = (configProvider.getApiBaseUrl() ?: repository.serverUrl).trimEnd('/')
        if (serverUrl.isBlank()) return
        val request = Request.Builder()
            .url("$serverUrl/api/v1/android/token/renew")
            .header("Authorization", "Bearer $jwt")
            .post("".toRequestBody("application/json".toMediaType()))
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                RrvLog.w(TAG, "Token renewal failed: ${e.message}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val renewed = runCatching {
                        gson.fromJson(it.body?.string(), Map::class.java)?.get("jwtSessionToken") as? String
                    }.getOrNull()
                    if (it.isSuccessful && !renewed.isNullOrBlank()) {
                        repository.deviceJwt = renewed
                    } else {
                        RrvLog.w(TAG, "Token renewal refused: HTTP ${it.code}")
                    }
                }
            }
        })
    }

    /** Refreshes the geofence zones this device watches. Any failure keeps the zones already stored. */
    fun fetchGeofences() {
        if (!repository.isEnrolled) return
        val serverUrl = (configProvider.getApiBaseUrl() ?: repository.serverUrl).trimEnd('/')
        val jwt = repository.deviceJwt
        if (serverUrl.isBlank() || jwt.isBlank()) return
        val request = Request.Builder()
            .url("$serverUrl/api/v1/geofences/device")
            .header("Authorization", "Bearer $jwt")
            .get()
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                RrvLog.w(TAG, "Geofence refresh failed: ${e.message}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val zones = try {
                        if (it.isSuccessful) GeofenceRuleActions.parseZones(it.body?.string().orEmpty()) else null
                    } catch (e: IOException) {
                        null
                    }
                    if (zones == null) {
                        RrvLog.w(TAG, "Geofence refresh ignored: HTTP ${it.code}")
                    } else {
                        repository.saveGeofences(zones)
                    }
                }
            }
        })
    }

    fun sendHeartbeat(deviceId: String, batteryLevel: Int, isCharging: Boolean) {
        if (deviceId.isBlank() || !repository.isEnrolled) return
        val serverUrl = (configProvider.getApiBaseUrl() ?: repository.serverUrl).trimEnd('/')
        if (serverUrl.isBlank()) return
        val jwt = repository.deviceJwt
        val endpoint = "$serverUrl/api/v1/devices/$deviceId/heartbeat"

        val payload = mapOf(
            "batteryLevel" to batteryLevel,
            "isCharging" to isCharging,
            "networkType" to "WIFI",
            "deviceTimestamp" to System.currentTimeMillis()
        )
        val body = gson.toJson(payload).toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(endpoint)
            .post(body)
            .apply { if (jwt.isNotBlank()) header("Authorization", "Bearer $jwt") }
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                RrvLog.w(TAG, "Heartbeat REST fallback failed to $endpoint: ${e.message}")
                if (e is java.net.UnknownHostException && !serverUrl.contains("127.0.0.1") && !serverUrl.contains("localhost")) {
                    RrvLog.i(TAG, "Attempting ADB reverse loopback heartbeat fallback to http://127.0.0.1:8080")
                    val fallbackEndpoint = "http://127.0.0.1:8080/api/v1/devices/$deviceId/heartbeat"
                    val fallbackReq = request.newBuilder().url(fallbackEndpoint).build()
                    httpClient.newCall(fallbackReq).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {}
                        override fun onResponse(call: Call, response: Response) {
                            val resp = response.body?.string() ?: ""
                            RrvLog.d(TAG, "Heartbeat loopback response status: ${response.code}")
                            response.close()
                        }
                    })
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val respStr = response.body?.string() ?: ""
                RrvLog.d(TAG, "Heartbeat response received: status=${response.code}")
                response.close()
            }
        })
    }

    /**
     * Canonical Policy Fetch & Application Pipeline by Policy Profile ID.
     * Hits GET /api/v1/policies/{policyId} with ETag If-None-Match support.
     */
    fun fetchAndApplyPolicyById(
        policyId: String,
        currentHash: String? = null,
        callback: ((Boolean) -> Unit)? = null
    ) {
        if (policyId.isBlank()) {
            callback?.invoke(false)
            return
        }
        val serverUrl = (configProvider.getApiBaseUrl() ?: repository.serverUrl).trimEnd('/')
        if (serverUrl.isBlank()) {
            callback?.invoke(false)
            return
        }
        val jwt = repository.deviceJwt
        val endpoint = "$serverUrl/api/v1/policies/$policyId"

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .get()

        if (jwt.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $jwt")
        }
        if (!currentHash.isNullOrBlank()) {
            reqBuilder.header("If-None-Match", "\"$currentHash\"")
        }

        val request = reqBuilder.build()
        RrvLog.net("Requesting policy profile by ID: policyId=$policyId, endpoint=$endpoint")

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                RrvLog.w(TAG, "Failed to fetch policy by ID: policyId=$policyId, error=${e.message}")
                val devId = app.mqttManager.getEffectiveDeviceId().ifBlank { repository.deviceId }
                if (devId.isNotBlank()) {
                    fetchAndApplyPolicy(devId, currentHash = currentHash, force = true, callback = callback)
                } else {
                    callback?.invoke(false)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (!response.isSuccessful) {
                    RrvLog.w(TAG, "Policy fetch by ID returned status: HTTP ${response.code}. Falling back to device policy endpoint")
                    response.close()
                    val devId = app.mqttManager.getEffectiveDeviceId().ifBlank { repository.deviceId }
                    if (devId.isNotBlank()) {
                        fetchAndApplyPolicy(devId, currentHash = currentHash, force = true, callback = callback)
                    } else {
                        callback?.invoke(false)
                    }
                    return
                }
                handlePolicyResponse(response, endpoint, force = true, callback = callback)
            }
        })
    }

    private var lastPolicyFetchTimestamp: Long = 0L
    private val MIN_POLICY_FETCH_INTERVAL_MS: Long = 60_000L

    /**
     * Canonical Policy Fetch & Application Pipeline by Device ID.
     * Hits dedicated GET /api/v1/policies/device/{deviceId} endpoint with ETag If-None-Match support.
     * Used on enrollment, boot, reconnect, and OTA sync.
     * Throttled to prevent tight loop hammering unless force=true.
     */
    @JvmOverloads
    fun fetchAndApplyPolicy(
        deviceId: String,
        currentHash: String? = null,
        force: Boolean = false,
        callback: ((Boolean) -> Unit)? = null
    ) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastPolicyFetchTimestamp < MIN_POLICY_FETCH_INTERVAL_MS)) {
            RrvLog.d(TAG, "Skipping redundant policy fetch — rate limit cooldown active (${(now - lastPolicyFetchTimestamp) / 1000}s ago).")
            callback?.invoke(true)
            return
        }

        val targetDeviceId = app.mqttManager.getEffectiveDeviceId().ifBlank { deviceId.ifBlank { repository.deviceId } }
        if (targetDeviceId.isBlank()) {
            callback?.invoke(false)
            return
        }
        val serverUrl = (configProvider.getApiBaseUrl() ?: repository.serverUrl).trimEnd('/')
        if (serverUrl.isBlank()) {
            callback?.invoke(false)
            return
        }
        lastPolicyFetchTimestamp = now
        val jwt = repository.deviceJwt
        val endpoint = "$serverUrl/api/v1/policies/device/$targetDeviceId"

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .get()

        if (jwt.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $jwt")
        }
        if (!currentHash.isNullOrBlank()) {
            reqBuilder.header("If-None-Match", "\"$currentHash\"")
        }

        val request = reqBuilder.build()
        RrvLog.net("Requesting policy for device: deviceId=$deviceId, endpoint=$endpoint (force=$force)")

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                RrvLog.w(TAG, "Failed to fetch policy from $endpoint: ${e.message}")
                if (e is java.net.UnknownHostException && !serverUrl.contains("127.0.0.1") && !serverUrl.contains("localhost")) {
                    RrvLog.i(TAG, "Attempting ADB reverse loopback policy fetch from http://127.0.0.1:8080")
                    val fallbackReq = request.newBuilder().url("http://127.0.0.1:8080/api/v1/policies/device/$deviceId").build()
                    httpClient.newCall(fallbackReq).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            callback?.invoke(false)
                        }
                        override fun onResponse(call: Call, response: Response) {
                            handlePolicyResponse(response, "http://127.0.0.1:8080/api/v1/policies/device/$deviceId", force, callback)
                        }
                    })
                    return
                }
                callback?.invoke(false)
            }

            override fun onResponse(call: Call, response: Response) {
                handlePolicyResponse(response, endpoint, force, callback)
            }
        })
    }

    private fun handlePolicyResponse(response: Response, sourceEndpoint: String, force: Boolean = false, callback: ((Boolean) -> Unit)? = null) {
        try {
            val code = response.code
            val etag = response.header("ETag")
            if (code == 304) {
                RrvLog.net("Policy not modified (304): sourceEndpoint=$sourceEndpoint, etag=$etag")
                callback?.invoke(true)
                return
            }
            val body = response.body?.string() ?: ""
            RrvLog.json("REST-NETWORK", "Policy Response status=$code, etag=$etag", body)

            if (!response.isSuccessful) {
                RrvLog.w(TAG, "Server returned non-success status $code for policy fetch")
                callback?.invoke(false)
                return
            }

            val policyDto = try { gson.fromJson(body, Map::class.java) } catch (_: Exception) { null }
            val rawPayload = policyDto?.get("payloadJson") ?: policyDto?.get("payload")
            val jsonToParse = when (rawPayload) {
                is String -> if (rawPayload.isNotBlank() && rawPayload != "{}") rawPayload else body
                is Map<*, *> -> gson.toJson(rawPayload)
                else -> body
            }

            val parsedPolicy = com.rrv.mdm.dpc.data.model.PolicyPayload.fromJson(jsonToParse)
            val topLevelVersion = (policyDto?.get("version") as? Number)?.toInt() ?: parsedPolicy.version
            val topLevelId = policyDto?.get("id")?.toString() ?: (policyDto?.get("policyId")?.toString() ?: parsedPolicy.policyId)
            val topLevelName = policyDto?.get("name")?.toString() ?: parsedPolicy.name

            val finalParsedPolicy = parsedPolicy.copy(
                policyId = topLevelId,
                version = topLevelVersion,
                name = if (topLevelName.isNotBlank()) topLevelName else parsedPolicy.name
            )
            val currentPolicy = repository.getActivePolicy()
            val isChanged = force || currentPolicy.policyId != finalParsedPolicy.policyId || currentPolicy.version != finalParsedPolicy.version || currentPolicy != finalParsedPolicy

            repository.saveActivePolicy(finalParsedPolicy)
            if (isChanged) {
                val app = context.applicationContext as? com.rrv.mdm.dpc.RrvMdmApplication
                app?.deviceManager?.applyPolicy(finalParsedPolicy, force = true)
                com.rrv.mdm.dpc.util.NotificationHelper.showPolicyNotification(context, finalParsedPolicy)
                context.sendBroadcast(android.content.Intent("com.rrv.mdm.ACTION_POLICY_UPDATED").setPackage(context.packageName))
                RrvLog.i(TAG, "Policy applied: policyName='${finalParsedPolicy.name}', version=${finalParsedPolicy.version}, allowedApps=${finalParsedPolicy.allowedKioskPackages.size}, kioskEnabled=${finalParsedPolicy.kioskModeEnabled}")
            } else {
                RrvLog.d(TAG, "Policy is unchanged (version=${finalParsedPolicy.version}) — skipping re-enforcement.")
            }
            callback?.invoke(true)
        } catch (e: Exception) {
            RrvLog.e(TAG, "Error parsing and applying fetched policy data: ${e.message}", e)
            callback?.invoke(false)
        } finally {
            response.close()
        }
    }
}
