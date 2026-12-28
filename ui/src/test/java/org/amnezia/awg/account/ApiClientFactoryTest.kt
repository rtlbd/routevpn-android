/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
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

    @Test
    fun theRefreshClientDiffersOnlyInItsConnections() {
        val config = ApiConfig(
            "https://api.example.com/",
            listOf("sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", "sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="),
            "ua",
            testInterceptor = { it.proceed(it.request()) },
        )
        val base = ApiClientFactory.baseClient(config)
        val refresh = ApiClientFactory.refreshClient(config, base)
        assertNotSame(base.connectionPool, refresh.connectionPool)
        assertEquals(2, refresh.certificatePinner.pins.size)
        assertEquals(base.certificatePinner, refresh.certificatePinner)
        assertEquals(
            listOf(base.connectTimeoutMillis, base.readTimeoutMillis, base.writeTimeoutMillis, base.callTimeoutMillis),
            listOf(refresh.connectTimeoutMillis, refresh.readTimeoutMillis, refresh.writeTimeoutMillis, refresh.callTimeoutMillis),
        )
        assertFalse(refresh.retryOnConnectionFailure)
        assertSame(config.testInterceptor, refresh.interceptors.last())
    }
}
