package com.rrv.mdm.dpc.geofence

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import com.rrv.mdm.dpc.data.model.GeofenceRule
import com.rrv.mdm.dpc.data.model.GeofenceZone

/** Reads the zones sent by the server and decides what a boundary crossing must do. */
object GeofenceRuleActions {

    private const val LOCK = "LOCK_DEVICE"
    private val gson = Gson()

    /** Null when the body is not a zone list, so the caller keeps the zones it already has. */
    fun parseZones(body: String): List<GeofenceZone>? = try {
        val type = object : TypeToken<List<GeofenceZone>>() {}.type
        gson.fromJson<List<GeofenceZone>>(body, type)
    } catch (e: JsonParseException) {
        null
    }

    /** Locks only when a rule asks for it. A zone without rules raises an alert and nothing more. */
    @Suppress("USELESS_CAST") // Gson leaves the list null when the field is missing
    fun shouldLock(zone: GeofenceZone, trigger: String): Boolean =
        (zone.rules as List<GeofenceRule>?).orEmpty()
            .any { it.transitionTrigger == trigger && it.actionType == LOCK }
}
