package com.rrv.mdm.dpc

import com.rrv.mdm.dpc.geofence.GeofenceRuleActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeofenceRuleActionsTest {

    private fun zone(rules: String) = GeofenceRuleActions.parseZones(
        """[{"id":"z1","name":"Depot","zoneType":"CIRCULAR","centerLatitude":12.97,"centerLongitude":77.59,"radiusMeters":200.0$rules}]"""
    )!!.single()

    private val lockOnExit = ""","rules":[{"transitionTrigger":"ON_EXIT","actionType":"LOCK_DEVICE"}]"""

    @Test
    fun locksOnlyOnTheTransitionTheRuleNames() {
        assertTrue(GeofenceRuleActions.shouldLock(zone(lockOnExit), "ON_EXIT"))
        assertFalse(GeofenceRuleActions.shouldLock(zone(lockOnExit), "ON_ENTER"))
    }

    @Test
    fun alertOnlyRuleNeverLocks() {
        val alert = zone(""","rules":[{"transitionTrigger":"ON_EXIT","actionType":"NOTIFY_SECOPS"}]""")
        assertFalse(GeofenceRuleActions.shouldLock(alert, "ON_EXIT"))
    }

    @Test
    fun zoneWithoutRulesNeverLocks() {
        assertFalse(GeofenceRuleActions.shouldLock(zone(""), "ON_EXIT"))
        assertFalse(GeofenceRuleActions.shouldLock(zone(""","rules":[]"""), "ON_EXIT"))
    }

    @Test
    fun serverZonesAreParsed() {
        assertEquals("Depot", zone(lockOnExit).name)
        assertEquals(200.0, zone(lockOnExit).radiusMeters, 0.0)
    }

    @Test
    fun anEmptyListClearsZonesButABadResponseDoesNot() {
        assertEquals(0, GeofenceRuleActions.parseZones("[]")!!.size)
        assertNull(GeofenceRuleActions.parseZones("<html>502</html>"))
        assertNull(GeofenceRuleActions.parseZones("""{"error":"nope"}"""))
        assertNull(GeofenceRuleActions.parseZones(""))
    }
}
