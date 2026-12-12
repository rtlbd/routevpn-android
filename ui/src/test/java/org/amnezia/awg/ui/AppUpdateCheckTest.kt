/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class AppUpdateCheckTest {
    private fun check(result: ApiResult<AppConfigDto>, versionCode: Int) =
        runBlocking { AppUpdateCheck.check({ result }, versionCode) }

    @Test
    fun olderBuildThanTheMinimumMustUpdate() {
        val config = AppConfigDto(minVersionCode = 20, latestVersionCode = 21, updateUrl = "https://example.com/app")
        assertEquals(UpdateRequired("https://example.com/app"), check(ApiResult.Success(config), 19))
    }

    @Test
    fun supportedBuildIsLeftAlone() {
        assertNull(check(ApiResult.Success(AppConfigDto(minVersionCode = 19, latestVersionCode = 25)), 19))
    }

    @Test
    fun failuresNeverAskForAnUpdate() {
        assertNull(check(ApiResult.NetworkError(IOException("offline")), 1))
        assertNull(check(ApiResult.UnexpectedResponse(500, null), 1))
        assertNull(runBlocking { AppUpdateCheck.check({ throw IllegalStateException("boom") }, 1) })
    }
}
