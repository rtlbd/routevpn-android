/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes

/**
 * The separate steps of ending a RouteVPN session on this phone. The app's implementation is
 * [RouteSignOutSteps] (TunnelManager, AccountRepository, the account DataStore); tests use fakes.
 * Implementations never log keys, tokens or configs.
 */
interface SignOutSteps {
    /**
     * Called first: from here until [endSignOut] the VPN screen applies no config (a connect or
     * local switch in flight cannot bring the tunnel up again while the session ends).
     */
    fun beginSignOut() = Unit

    /** Called last, whatever happened. */
    fun endSignOut() = Unit

    /**
     * Brings the RouteVPN tunnel DOWN through `TunnelManager.setTunnelState` and returns once the
     * engine has stopped it. True if it is down (or was never up).
     */
    suspend fun stopTunnel(): Boolean

    /** Best-effort `POST /auth/logout`, then forgets the tokens even if the server call failed. */
    suspend fun endSession()

    /** Deletes the RouteVPN tunnel and its stored config (the config holds the device private key). */
    suspend fun deleteTunnel()

    /** Removes the RouteVPN tunnel from the remembered running set and last used tunnel. */
    suspend fun forgetTunnelState()

    /** Deletes the device WireGuard key pair. */
    suspend fun clearDeviceKey()

    /** Forgets the chosen server location (back to AUTO). */
    suspend fun clearSelectedLocation()

    /** Removes the stored fleet network profile (`account/network`). */
    suspend fun clearNetworkProfile()
}

/**
 * Log out and post-delete cleanup, in the order the security rules ask for (secure-config-storage,
 * vpn-lifecycle): the tunnel goes DOWN first, then the server session ends, then local data is
 * removed. Every step runs even if an earlier one failed, and the whole sequence finishes even if
 * the calling screen goes away (NonCancellable). Plain Kotlin, JVM-tested.
 *
 * Not for a refresh token the server rejected: then only the login screen opens and a running VPN
 * keeps running (product rule), so nothing here is called.
 */
class SignOutUseCase(
    private val steps: SignOutSteps,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    /** Log out: tunnel down, server logout, tokens, tunnel config, device key, location, network profile. */
    suspend fun signOut(): Unit = withContext(NonCancellable) {
        signingOut {
            run("stop tunnel") { steps.stopTunnel() }
            run("end session") { steps.endSession() }
            clearLocal()
        }
    }

    /**
     * After `AccountRepository.deleteAccount` succeeded (it already ended the session): tunnel down,
     * then the same local cleanup as [signOut].
     */
    suspend fun afterAccountDeleted(): Unit = withContext(NonCancellable) {
        signingOut {
            run("stop tunnel") { steps.stopTunnel() }
            clearLocal()
        }
    }

    private suspend fun signingOut(block: suspend () -> Unit) {
        steps.beginSignOut()
        try {
            block()
        } finally {
            steps.endSignOut()
        }
    }

    private suspend fun clearLocal() {
        run("delete tunnel") { steps.deleteTunnel() }
        run("forget tunnel state") { steps.forgetTunnelState() }
        run("clear device key") { steps.clearDeviceKey() }
        run("clear location") { steps.clearSelectedLocation() }
        run("clear network profile") { steps.clearNetworkProfile() }
    }

    private suspend fun run(name: String, step: suspend () -> Any?) {
        try {
            step()
        } catch (e: CancellationException) {
            // Only reachable if a step cancels itself; keep cleaning up.
            log("Sign-out step interrupted: $name", e)
        } catch (e: Exception) {
            log("Sign-out step failed: $name", e)
        }
    }
}

/**
 * Deletes the account (Google Play requirement). The server call runs first, while the tunnel may
 * still be up: with Always-on lockdown the API is reachable only through the tunnel. Only after the
 * server confirmed does [SignOutUseCase.afterAccountDeleted] bring the tunnel down and clear the
 * phone. [confirmation] is the password (email accounts) or the card number (card accounts); it is
 * passed on as is and never stored or logged.
 */
class DeleteAccountUseCase(
    private val deleteOnServer: suspend (confirmation: String) -> ApiResult<Unit>,
    private val signOut: SignOutUseCase,
) {
    suspend operator fun invoke(confirmation: String): ApiResult<Unit> {
        if (confirmation.isBlank()) return ApiResult.Failure(0, ErrorCodes.VALIDATION_FAILED, null)
        val result = deleteOnServer(confirmation)
        if (result is ApiResult.Success) signOut.afterAccountDeleted()
        return result
    }
}
