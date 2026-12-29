/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** A feature flag as the Core last sent it, and when (wall clock). */
data class StoredFlag(val on: Boolean, val atMillis: Long) {
    /** On, if it is at most [maxAgeMillis] old at [nowMillis] and not from the future. */
    fun isOnAt(nowMillis: Long, maxAgeMillis: Long): Boolean = on && atMillis <= nowMillis && nowMillis - atMillis <= maxAgeMillis
}

/**
 * Reads the optional `features` block of `GET /app/config`. Like `links` and `about`, the block
 * stays raw JSON so a malformed one never fails the response: a block that is missing, null or not
 * an object, a key that is missing, and a value that is not a JSON boolean (`"true"` in quotes
 * included) all read as "off". Plain Kotlin, JVM-tested.
 */
object AppFeatures {
    private const val LOCAL_SWITCHING = "local_switching"
    private const val PREPARE_CONNECT = "prepare_connect"

    /**
     * `features.local_switching`: every account may read its device's network profile
     * (`GET /devices/{id}/network`, the Core's `VPN_FLEET_MODE=all`). False when not sent.
     */
    fun localSwitching(features: JsonElement?): Boolean = isOn(features, LOCAL_SWITCHING)

    /** `features.prepare_connect`: `POST /vpn/connect` accepts `prepare`. False when not sent. */
    fun prepareConnect(features: JsonElement?): Boolean = isOn(features, PREPARE_CONNECT)

    private fun isOn(features: JsonElement?, key: String): Boolean {
        val value = (features as? JsonObject)?.get(key) as? JsonPrimitive ?: return false
        return !value.isString && value.booleanOrNull == true
    }
}
