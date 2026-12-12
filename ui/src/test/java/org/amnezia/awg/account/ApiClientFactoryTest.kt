/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ApiClientFactoryTest {
    @Test
    fun appendsTheVersionPath() {
        assertEquals("https://api.example.com/api/v1/", ApiClientFactory.apiUrl("https://api.example.com").toString())
        assertEquals("https://api.example.com/api/v1/", ApiClientFactory.apiUrl("https://api.example.com/").toString())
    }

    @Test
    fun refusesCleartext() {
        assertThrows(IllegalArgumentException::class.java) { ApiClientFactory.apiUrl("http://api.example.com/") }
    }

    @Test
    fun needsABackupPin() {
        val onePin = ApiConfig("https://api.example.com/", listOf("sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="), "ua")
        assertThrows(IllegalArgumentException::class.java) { ApiClientFactory.baseClient(onePin) }
        val twoPins = ApiConfig(
            "https://api.example.com/",
            listOf("sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", "sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="),
            "ua",
        )
        ApiClientFactory.baseClient(twoPins)
    }
}
