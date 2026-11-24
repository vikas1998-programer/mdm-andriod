package com.rrv.mdm.dpc

import com.google.gson.Gson
import com.rrv.mdm.dpc.data.model.DeviceTelemetryPayload
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AND-021: when the device cannot read its serial, the payload carries no serial at all - never a placeholder. */
class UnknownSerialPayloadTest {

    private fun payload(serial: String?) = DeviceTelemetryPayload(
        deviceId = "id-1", serialNumber = serial, imei = null, manufacturer = "m", model = "x",
        osVersion = "14", sdkInt = 34, batteryLevel = 50, isCharging = false, batteryTemperature = 30f,
        freeStorageBytes = 1, totalStorageBytes = 2, freeRamBytes = 1, latitude = null, longitude = null,
        gpsAccuracy = null, wifiSsid = null, carrierName = null, isKnoxAttested = false,
        activePolicyId = null, isGeofenceCompliant = true
    )

    @Test
    fun `missing serial is omitted from the json`() {
        val json = Gson().toJson(payload(null))
        assertFalse(json.contains("serialNumber"))
        assertFalse(json.contains("DEV-"))
        assertFalse(json.contains("UNKNOWN_SERIAL"))
    }

    @Test
    fun `a real serial is sent unchanged`() {
        assertTrue(Gson().toJson(payload("R5CR111K3GX")).contains("\"serialNumber\":\"R5CR111K3GX\""))
    }
}
