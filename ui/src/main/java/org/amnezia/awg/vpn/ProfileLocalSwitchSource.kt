/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.amnezia.awg.account.DeviceKeys
import org.amnezia.awg.account.network.NetworkProfile
import org.amnezia.awg.account.network.NetworkProfileRepository
import org.amnezia.awg.account.network.ProfileRefreshResult
import org.amnezia.awg.account.network.RefreshReason
import org.amnezia.awg.crypto.KeyPair

/**
 * [LocalSwitchSource] over the account layer: the profile from [profiles] (no network I/O except
 * [refreshAfterFailedSwitch] and an unconfirmed [profile], which the repository limits) and the
 * device key from [keys] (never created here: a missing key means the Core path, which registers the
 * phone). Plain Kotlin.
 *
 * @param refused starts the refresh of [refreshAfterRefusal] (`NetworkProfileRefresher.onConnectRefused`).
 */
class ProfileLocalSwitchSource(
    private val profiles: NetworkProfileRepository,
    private val keys: DeviceKeys,
    private val refused: () -> Unit,
) : LocalSwitchSource {
    override suspend fun enabled(): Boolean = orNull { profiles.enabled.first() } ?: false

    /** The kill-switch-aware profile ([NetworkProfileRepository.profileForSwitch]). */
    override suspend fun profile(): NetworkProfile? = orNull { profiles.profileForSwitch() }

    /** The same rule without a request ([NetworkProfileRepository.profileForAuto]). */
    override suspend fun profileForAuto(): NetworkProfile? = orNull { profiles.profileForAuto() }

    override suspend fun refreshAfterFailedSwitch(): ProfileRefreshResult = profiles.refresh(RefreshReason.SWITCH_FAILED)

    override fun refreshAfterRefusal() = refused()

    override suspend fun deviceKey(): KeyPair? = orNull { keys.current() }

    private suspend fun <T> orNull(read: suspend () -> T): T? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
