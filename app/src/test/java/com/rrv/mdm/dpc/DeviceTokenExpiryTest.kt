package com.rrv.mdm.dpc

import com.rrv.mdm.dpc.network.DeviceTokenExpiry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class DeviceTokenExpiryTest {

    private val now = 1_000_000L
    private val day = 86_400L

    private fun token(payload: String) =
        "header." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) + ".signature"

    @Test
    fun renewsWhenFewerThanFifteenDaysRemain() {
        assertTrue(DeviceTokenExpiry.needsRenewal(token("""{"exp":${now + 14 * day}}"""), now))
    }

    @Test
    fun leavesAFreshTokenAlone() {
        assertFalse(DeviceTokenExpiry.needsRenewal(token("""{"exp":${now + 29 * day}}"""), now))
    }

    @Test
    fun ignoresAnythingThatIsNotAReadableToken() {
        assertFalse(DeviceTokenExpiry.needsRenewal("", now))
        assertFalse(DeviceTokenExpiry.needsRenewal("not-a-token", now))
        assertFalse(DeviceTokenExpiry.needsRenewal(token("""{"sub":"x"}"""), now))
        assertFalse(DeviceTokenExpiry.needsRenewal("a.%%%.c", now))
    }
}
