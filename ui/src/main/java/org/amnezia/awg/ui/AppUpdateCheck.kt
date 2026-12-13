/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import kotlinx.coroutines.CancellationException
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.vpn.UpdatePolicy

/**
 * Asks `GET /app/config` (no session needed) whether this build is still supported. Used where no
 * VPN screen runs yet (the login screen); the VPN screen does the same check in `VpnController`.
 * Both get the call from `AppInfoRepository.appConfig` (live answer, never the stored links copy).
 * Plain Kotlin, JVM-tested. Any failure (offline, server error) means "no update required": the
 * check must never lock a user out.
 */
object AppUpdateCheck {
    /** Returns the update to ask for, or null if this build is fine or the check failed. */
    suspend fun check(appConfig: suspend () -> ApiResult<AppConfigDto>, versionCode: Int): UpdateRequired? {
        val result = try {
            appConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        if (result !is ApiResult.Success || !UpdatePolicy.isUpdateRequired(result.value, versionCode)) return null
        return UpdateRequired(result.value.updateUrl)
    }
}

/** `/app/config` `min_version_code` is above this build; [updateUrl] is where to get the update. */
data class UpdateRequired(val updateUrl: String?)
