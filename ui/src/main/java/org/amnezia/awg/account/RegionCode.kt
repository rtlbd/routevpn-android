/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

/**
 * Server locations: [AUTO] (the Core chooses) or a Core region code such as `sg` or `us-east`
 * (`GET /vpn/servers`, `POST /vpn/connect`). Plain Kotlin.
 */
object RegionCode {
    /** The app's value for "let the Core choose"; never sent (connect leaves `region_code` out). */
    const val AUTO = "auto"

    private val PATTERN = Regex("^[a-z]{2}(-[a-z0-9]{1,16})?$")

    /**
     * [code] lower-cased if it is a region code, else [AUTO]. A two-letter country code stored by
     * an older version ("SG") becomes the region of that name ("sg").
     */
    fun normalize(code: String?): String {
        val value = code?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        return if (value != AUTO && PATTERN.matches(value)) value else AUTO
    }
}
