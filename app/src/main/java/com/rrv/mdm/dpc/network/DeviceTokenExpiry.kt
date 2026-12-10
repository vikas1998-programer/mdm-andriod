package com.rrv.mdm.dpc.network

import com.google.gson.JsonParser
import java.util.Base64

/** Decides when the device token is close enough to expiry to ask for a new one. */
object DeviceTokenExpiry {

    private const val RENEW_BEFORE_SECONDS = 15 * 86_400L

    fun needsRenewal(jwt: String, nowSeconds: Long): Boolean {
        val parts = jwt.split(".")
        if (parts.size != 3) return false
        val expiresAt = runCatching {
            JsonParser.parseString(String(Base64.getUrlDecoder().decode(parts[1]))).asJsonObject.get("exp").asLong
        }.getOrNull() ?: return false
        return expiresAt - nowSeconds < RENEW_BEFORE_SECONDS
    }
}
