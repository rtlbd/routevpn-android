/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.CardActivateRequest
import org.amnezia.awg.account.api.CardDeviceRequest
import org.amnezia.awg.account.api.CardRedeemRequest
import org.amnezia.awg.account.api.ConnectRequest
import org.amnezia.awg.account.api.ConnectionDto
import org.amnezia.awg.account.api.CoreSubscriptionDto
import org.amnezia.awg.account.api.Credentials
import org.amnezia.awg.account.api.DeleteAccountRequest
import org.amnezia.awg.account.api.DeviceCreateRequest
import org.amnezia.awg.account.api.DeviceDto
import org.amnezia.awg.account.api.EmailCodeRequest
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.ForgotPasswordRequest
import org.amnezia.awg.account.api.IdentifyRequest
import org.amnezia.awg.account.api.IdentifyResponse
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ProfilePatch
import org.amnezia.awg.account.api.ResendCodeRequest
import org.amnezia.awg.account.api.ResetPasswordCodeRequest
import org.amnezia.awg.account.api.RouteApi
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.api.TokenPairDto
import org.amnezia.awg.account.api.VpnConfigDto
import org.amnezia.awg.account.api.apiCall
import org.amnezia.awg.account.api.apiResponse
import org.amnezia.awg.account.api.map
import org.amnezia.awg.account.api.then
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionManager
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.account.session.toAccountUser
import org.amnezia.awg.account.store.AccountSnapshot
import org.amnezia.awg.account.store.AccountSnapshotCache
import java.util.Locale

/** How this phone registers itself: a name for the device list and the app version. */
data class DeviceIdentity(val name: String, val appVersion: String? = null)

/** Why a one-time code is sent (`POST /auth/resend-code`). */
enum class OtpPurpose(val wire: String) {
    VERIFY_EMAIL(ResendCodeRequest.PURPOSE_VERIFY_EMAIL),
    RESET_PASSWORD(ResendCodeRequest.PURPOSE_RESET_PASSWORD),
}

/**
 * Sign-in, sign-out, account data and VPN configs, against the RouteVPN Core API
 * (docs/api/core-api.md). Plain Kotlin: no Android types, JVM-testable. Callers run on any
 * dispatcher; network calls suspend on OkHttp's threads.
 *
 * This phone is a device of the account (`POST /devices`), registered at the first connect (or
 * by `POST /cards/activate` for a card sign-in) with a key pair made on the phone: the private
 * key never leaves it. The Core's device id is kept in [devices]; a new sign-in forgets it.
 *
 * Signing out does not touch the tunnel: the caller brings the tunnel down first through
 * `TunnelManager` (vpn-lifecycle rules), then calls [signOut].
 *
 * The last plan and regions ([subscription], [locations]) and the server of the last config
 * ([rememberServer]) are kept in [snapshot] for the signed-in account, so the screens can show
 * them at once and offline ([cachedSubscription], [cachedLocations], [lastServer]). Only for
 * display: connects always ask the Core. Cleared on every sign-in, sign-out and account deletion;
 * a failure to read or write it never fails an API call.
 */
class AccountRepository(
    private val api: RouteApi,
    private val session: SessionManager,
    private val device: suspend () -> DeviceIdentity,
    private val keys: DeviceKeys,
    private val devices: CoreDeviceStore,
    private val json: Json,
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    private val pollTimeoutMillis: Long = POLL_TIMEOUT_MILLIS,
    private val snapshot: AccountSnapshotCache = AccountSnapshotCache.NONE,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    val state: StateFlow<SessionState> = session.state

    /** One device registration at a time (two connects must not register the phone twice). */
    private val registration = Mutex()

    /** The name typed at registration, set with `PATCH /profile` once the address is confirmed. */
    @Volatile
    private var pendingName: Pair<String, String>? = null

    /**
     * The password chosen at registration, sent with the code so that it stays the account's
     * password: the Core removes a password the code request does not repeat. In memory only;
     * after a restart the code confirms the address without it and the user sets a password with
     * "Forgot password".
     */
    @Volatile
    private var pendingPassword: Pair<String, String>? = null

    /** Reads the stored session; call once at start-up. */
    suspend fun restore() = session.restore()

    /** [restore], unless this process already knows the session (signed in or out). */
    suspend fun restoreIfNeeded() {
        if (state.value is SessionState.Unknown) restore()
    }

    /** The signed-in account, or null. */
    val currentUser: AccountUser?
        get() = (state.value as? SessionState.SignedIn)?.user

    /** First login step for an email: does it have an account, and is it verified? */
    suspend fun identify(email: String): ApiResult<IdentifyResponse> =
        apiCall(json) { api.identify(IdentifyRequest(normalizeEmail(email))).data }

    /**
     * Signs in with e-mail and password. An account with two-factor authentication (staff,
     * resellers) is refused with [ErrorCodes.TWO_FACTOR_ACCOUNT]: it uses the web dashboard.
     */
    suspend fun signIn(email: String, password: String): ApiResult<AccountUser> {
        val address = normalizeEmail(email)
        return apiCall(json) { api.login(Credentials(address, password)).data }.then { result ->
            val tokens = result.tokens
            when {
                result.mfaRequired -> ApiResult.Failure(0, ErrorCodes.TWO_FACTOR_ACCOUNT, null)
                tokens == null -> ApiResult.UnexpectedResponse(200, null)
                else -> startSession(tokens, address)
            }
        }
    }

    /**
     * Signs in with a prepaid card ([input] may contain spaces or dashes): creates the card
     * account on first use, or signs the account in again on this phone. A number that is not
     * 12 digits or fails its check digit is refused here, without calling the server.
     *
     * The phone is registered with a new key pair in the same request. A card account whose term
     * has ended is signed in without a device; it renews with [redeemCard] and registers the phone
     * at the next connect.
     */
    suspend fun signInWithCard(input: String): ApiResult<AccountUser> {
        val digits = CardNumber.normalize(input)
            ?: return ApiResult.Failure(0, ErrorCodes.INVALID_CARD_FORMAT, null)
        val identity = device()
        val publicKey = keys.replace().publicKey.toBase64()
        val body = CardActivateRequest(
            digits,
            CardDeviceRequest(identity.name, PLATFORM, identity.appVersion, publicKey),
        )
        return apiCall(json) { api.activateCard(body).data }.then { activation ->
            when (val started = startSession(activation.tokens, null)) {
                is ApiResult.Success -> {
                    activation.device?.let { devices.set(CoreDevice(it.id, publicKey)) }
                    started
                }
                else -> started
            }
        }
    }

    /**
     * Creates an account waiting for e-mail confirmation; the server e-mails a 6-digit code for
     * [verifyEmail]. It answers the same whether or not the address is registered. [name] is set
     * on the profile after the first sign-in.
     */
    suspend fun register(email: String, password: String, name: String): ApiResult<Unit> {
        val address = normalizeEmail(email)
        val result = apiCall(json) { api.register(Credentials(address, password)) }
        if (result is ApiResult.Success) rememberRegistration(address, password, name)
        return result
    }

    /**
     * Keeps the name and password (in memory only) that [verifyEmail] applies to [email]. For a
     * sign-up with an address that is registered but not confirmed: it needs only a new code.
     */
    fun rememberRegistration(email: String, password: String, name: String) {
        val address = normalizeEmail(email)
        pendingName = name.trim().takeIf { it.isNotEmpty() }?.let { address to it }
        pendingPassword = address to password
    }

    /**
     * Confirms the e-mail with its 6-digit code and signs in. Null when the address is confirmed
     * but the account must sign in with its password (accounts with permissions). Sends the
     * password registered in this process for the same address, if any.
     */
    suspend fun verifyEmail(email: String, code: String): ApiResult<AccountUser?> {
        val address = normalizeEmail(email)
        val password = pendingPassword?.takeIf { it.first == address }?.second
        return apiResponse(json) { api.verifyEmailCode(EmailCodeRequest(address, code.trim(), password)) }.then { response ->
            if (response.isSuccessful) pendingPassword = null
            val tokens = response.body()?.data
            when {
                response.code() == 204 -> ApiResult.Success(null)
                tokens == null -> ApiResult.UnexpectedResponse(response.code(), null)
                else -> startSession(tokens, address)
            }
        }
    }

    /** Sends a new code. The server answers the same whether or not the address exists. */
    suspend fun resendOtp(email: String, purpose: OtpPurpose): ApiResult<Unit> =
        apiCall(json) { api.resendCode(ResendCodeRequest(normalizeEmail(email), purpose.wire)) }

    /** E-mails a reset code if the account exists; answers the same either way. */
    suspend fun forgotPassword(email: String): ApiResult<Unit> =
        apiCall(json) { api.forgotPassword(ForgotPasswordRequest(normalizeEmail(email))) }

    /** Sets a new password with the e-mailed code. The server signs out every device; sign in afterwards. */
    suspend fun resetPassword(email: String, code: String, newPassword: String): ApiResult<Unit> =
        apiCall(json) { api.resetPassword(ResetPasswordCodeRequest(normalizeEmail(email), code.trim(), newPassword)) }

    /** Reads the profile again and keeps the stored account details in step. */
    suspend fun refreshProfile(): ApiResult<AccountUser> = whenSignedIn {
        apiCall(json) { api.profile().data.toAccountUser() }.also { result ->
            if (result is ApiResult.Success) session.updateUser(result.value)
        }
    }

    /**
     * The plan: the current subscription, or else the last one (ended), or none. Devices in use
     * come with the current subscription.
     */
    suspend fun subscription(): ApiResult<SubscriptionDto> = whenSignedIn {
        apiCall(json) { api.currentSubscription().data }.then { current ->
            if (current != null) {
                ApiResult.Success(current.toSubscription(current.status == STATUS_ACTIVE))
            } else {
                apiCall(json) { api.subscriptions(1).data.firstOrNull() }
                    .map { last -> last?.toSubscription(active = false) ?: SubscriptionDto(active = false) }
            }
        }.also { result ->
            if (result is ApiResult.Success) {
                val at = wallClock()
                remember { it.copy(subscription = result.value, subscriptionAtMillis = at) }
            }
        }
    }

    /** The plan [subscription] answered last for the signed-in account, or null. No network. */
    suspend fun cachedSubscription(): SubscriptionDto? = mine()?.subscription

    /** The regions [locations] answered last for the signed-in account, or null. No network. */
    suspend fun cachedLocations(): List<LocationDto>? = mine()?.locations

    /** The server of the config the tunnel was given last ([rememberServer]), or null. No network. */
    suspend fun lastServer(): ServerDto? = mine()?.lastServer

    /** Remembers the server of the config just given to the tunnel (null: unknown). */
    suspend fun rememberServer(server: ServerDto?) = remember { it.copy(lastServer = server) }

    /** Adds a prepaid card's time to this account. The number is checked on the phone first, as for sign-in. */
    suspend fun redeemCard(input: String): ApiResult<SubscriptionDto> {
        val digits = CardNumber.normalize(input)
            ?: return ApiResult.Failure(0, ErrorCodes.INVALID_CARD_FORMAT, null)
        return whenSignedIn {
            apiCall(json) { api.redeemCard(CardRedeemRequest(digits)).data }.then { subscription() }
        }
    }

    /**
     * Deletes the account (Google Play requirement). [confirmation] is the password for e-mail
     * accounts and a card number the account redeemed for card accounts. On success the session
     * on this device is ended; the caller then removes the tunnel and other local data.
     */
    suspend fun deleteAccount(confirmation: String): ApiResult<Unit> {
        val user = currentUser ?: return ApiResult.Failure(0, ErrorCodes.NOT_SIGNED_IN, null)
        val body = when (user.kind) {
            AccountKind.EMAIL -> DeleteAccountRequest(password = confirmation)
            AccountKind.CARD -> DeleteAccountRequest(
                cardCode = CardNumber.normalize(confirmation)
                    ?: return ApiResult.Failure(0, ErrorCodes.INVALID_CARD_FORMAT, null),
            )
        }
        val result = apiCall(json) { api.deleteAccount(body) }
        if (result is ApiResult.Success) withContext(NonCancellable) { endLocally() }
        return result
    }

    /** Regions the plan includes, in the server's order. The app adds AUTO itself. */
    suspend fun locations(): ApiResult<List<LocationDto>> = whenSignedIn {
        apiCall(json) { api.servers().data }.map { servers ->
            servers.filter { it.allowed }.map {
                LocationDto(it.regionCode.lowercase(Locale.ROOT), it.countryCode.uppercase(Locale.ROOT), it.cities, it.load)
            }
        }.also { result ->
            if (result is ApiResult.Success) remember { it.copy(locations = result.value) }
        }
    }

    /**
     * A tunnel config for this phone in [location] ([RegionCode.AUTO] or a region code).
     * Registers the phone first if needed (with a new key pair), asks the Core for the connection
     * and waits until the server has confirmed it. The config has no `PrivateKey`: the caller adds
     * the one from [DeviceKeys.current] (see `org.amnezia.awg.vpn.RouteConfig`).
     */
    suspend fun vpnConfig(location: String): ApiResult<VpnConfigDto> = whenSignedIn {
        val region = RegionCode.normalize(location).takeIf { it != RegionCode.AUTO }
        var result = ensureDevice().then { connect(it, region) }
        if (result.isLostDevice()) {
            // The device was removed (from the devices list, the dashboard, or by a card sign-in
            // elsewhere): register the phone again, once.
            devices.clear()
            result = ensureDevice().then { connect(it, region) }
        }
        result
    }

    /** The account's devices; [DeviceDto.current] marks this phone. */
    suspend fun devices(): ApiResult<List<DeviceDto>> = whenSignedIn {
        val mine = devices.get()?.id
        apiCall(json) { api.devices().data }.map { list ->
            list.map { DeviceDto(it.id, it.name, it.lastSeenAt ?: it.createdAt, it.id == mine) }
        }
    }

    /** Removes a device and its VPN peer, freeing a slot. */
    suspend fun removeDevice(id: String): ApiResult<Unit> = whenSignedIn {
        apiCall(json) { api.removeDevice(id) }.also {
            if (it is ApiResult.Success && devices.get()?.id == id) devices.clear()
        }
    }

    /**
     * The raw `GET /app/config` (minimum and latest app version, links, about texts). Works signed
     * out: the session manager never adds a token to it or refreshes for it. The app calls it only
     * through `org.amnezia.awg.appinfo.AppInfoRepository`, which owns it (TTL, one call at a time,
     * stores the links); do not call it from screens.
     */
    suspend fun appConfig(): ApiResult<AppConfigDto> = apiCall(json) { api.appConfig(PLATFORM).data }

    /** The raw `GET /app/pages/{page}`, signed in or out. Only for `org.amnezia.awg.pages.PageRepository`. */
    suspend fun appPage(page: String): ApiResult<JsonElement> = apiCall(json) { api.appPage(page).data }

    /**
     * Ends the session: removes this phone from the account's devices and revokes the session on
     * the server (both best effort), then forgets everything stored on the phone even if the
     * server calls failed.
     */
    suspend fun signOut() {
        withContext(NonCancellable) {
            pendingPassword = null
            if (state.value is SessionState.SignedIn) {
                devices.get()?.let { mine -> apiCall(json) { api.removeDevice(mine.id) } }
                apiCall(json) { api.logout() }
            }
            endLocally()
        }
    }

    private suspend fun endLocally() {
        try {
            devices.clear()
            forgetSnapshot()
        } finally {
            session.end()
        }
    }

    /** The stored snapshot when it belongs to the signed-in account. */
    private suspend fun mine(): AccountSnapshot? {
        val id = currentUser?.id ?: return null
        return guarded("read") { snapshot.get() }?.takeIf { it.accountId == id }
    }

    /** Changes the signed-in account's snapshot; nothing when signed out. */
    private suspend fun remember(change: (AccountSnapshot) -> AccountSnapshot) {
        val id = currentUser?.id ?: return
        guarded("write") { snapshot.update(id, change) }
    }

    private suspend fun forgetSnapshot() {
        guarded("clear") { snapshot.clear() }
    }

    /** A snapshot step: its failure is logged (class name only) and ignored. */
    private suspend fun <T> guarded(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Account snapshot: $what failed", e)
        null
    }

    /**
     * Reads the profile with the new access token, then stores the session. [email] is the
     * address signed in with, for the name given at registration.
     */
    private suspend fun startSession(tokens: TokenPairDto, email: String?): ApiResult<AccountUser> {
        val profile = apiCall(json) { api.profileWith(BEARER + tokens.accessToken).data }
        if (profile !is ApiResult.Success) return profile.map { it.toAccountUser() }
        devices.clear()
        // Another account may have used this phone (a session that ended without sign-out).
        forgetSnapshot()
        var user = session.start(tokens, profile.value.toAccountUser())
        val name = pendingName
        if (name != null && email != null && name.first == email) {
            pendingName = null
            if (user.name == null) {
                val patched = apiCall(json) { api.updateProfile(ProfilePatch(name.second)).data.toAccountUser() }
                if (patched is ApiResult.Success) {
                    session.updateUser(patched.value)
                    user = patched.value
                }
            }
        }
        return ApiResult.Success(user)
    }

    /** This phone's device id, registering the phone with a new key pair if it has none. */
    private suspend fun ensureDevice(): ApiResult<String> = registration.withLock {
        val stored = devices.get()
        val current = keys.current()?.publicKey?.toBase64()
        if (stored != null && stored.publicKey == current) return@withLock ApiResult.Success(stored.id)
        val identity = device()
        val publicKey = keys.replace().publicKey.toBase64()
        apiCall(json) {
            api.registerDevice(DeviceCreateRequest(identity.name, PLATFORM, identity.appVersion, publicKey)).data
        }.map { registered ->
            devices.set(CoreDevice(registered.id, publicKey))
            registered.id
        }
    }

    private suspend fun connect(deviceId: String, region: String?): ApiResult<VpnConfigDto> {
        val started = apiCall(json) { api.connect(ConnectRequest(deviceId, region)).data }
        if (started is ApiResult.Failure && started.status == 403 && started.code == ErrorCodes.FORBIDDEN) {
            return ApiResult.Failure(403, ErrorCodes.REGION_NOT_ALLOWED, started.message)
        }
        return started.then { awaitActive(it) }
    }

    /** Polls the connection until the server has confirmed it, for at most [pollTimeoutMillis]. */
    private suspend fun awaitActive(first: ConnectionDto): ApiResult<VpnConfigDto> {
        var connection = first
        var waited = 0L
        while (true) {
            val config = connection.config
            val server = connection.server
            when (connection.status) {
                STATUS_ACTIVE -> return if (config != null && server != null) {
                    ApiResult.Success(VpnConfigDto(ServerDto(server.regionCode, server.countryCode, server.city), config.text))
                } else {
                    ApiResult.UnexpectedResponse(200, null)
                }
                STATUS_PROVISIONING -> Unit
                else -> return ApiResult.Failure(0, ErrorCodes.CONNECTION_NOT_READY, null)
            }
            if (waited >= pollTimeoutMillis) return ApiResult.Failure(0, ErrorCodes.CONNECTION_NOT_READY, null)
            delay(pollIntervalMillis)
            waited += pollIntervalMillis
            when (val next = apiCall(json) { api.connection(connection.id).data }) {
                is ApiResult.Success -> connection = next.value
                else -> return next.then { ApiResult.UnexpectedResponse(null, null) }
            }
        }
    }

    /** 404 (device gone) or 409 `conflict` (device revoked) from `POST /vpn/connect`. */
    private fun ApiResult<*>.isLostDevice(): Boolean =
        this is ApiResult.Failure && (status == 404 || (status == 409 && code == ErrorCodes.CONFLICT))

    private fun CoreSubscriptionDto.toSubscription(active: Boolean) = SubscriptionDto(
        active = active,
        plan = plan?.name?.takeIf { it.isNotBlank() } ?: plan?.code,
        expiresAt = endsAt,
        deviceLimit = deviceLimit,
        devicesUsed = devicesUsed ?: 0,
    )

    private inline fun <T> whenSignedIn(block: () -> ApiResult<T>): ApiResult<T> =
        if (state.value is SessionState.SignedIn) block()
        else ApiResult.Failure(0, ErrorCodes.NOT_SIGNED_IN, null)

    private fun normalizeEmail(email: String) = email.trim().lowercase(Locale.ROOT)

    companion object {
        /** `platform` of `POST /devices` and `GET /app/config`. */
        const val PLATFORM = "android"

        const val POLL_INTERVAL_MILLIS = 1_000L
        const val POLL_TIMEOUT_MILLIS = 30_000L

        private const val BEARER = "Bearer "
        private const val STATUS_ACTIVE = "active"
        private const val STATUS_PROVISIONING = "provisioning"
    }
}
