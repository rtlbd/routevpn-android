/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import org.amnezia.awg.account.store.SecretUnavailableException
import java.util.Locale

/** How this phone registers itself: a name for the device list and the app version. */
data class DeviceIdentity(val name: String, val appVersion: String? = null)

/** Why a one-time code is sent (`POST /auth/resend-code`). */
enum class OtpPurpose(val wire: String) {
    VERIFY_EMAIL(ResendCodeRequest.PURPOSE_VERIFY_EMAIL),
    RESET_PASSWORD(ResendCodeRequest.PURPOSE_RESET_PASSWORD),
}

/** What [AccountRepository.prepare] ended with. */
enum class PrepareOutcome {
    /** The Core has set the phone up (or is about to finish): the next connect finds it ready. */
    DONE,

    /**
     * Nothing to prepare (any more): no marker, the phone was removed, the session ended, or the
     * registration was refused for a reason another try would only meet again (device limit).
     */
    DROPPED,

    /** Refused or no answer; the marker stays for a later try. */
    FAILED,
}

/**
 * Sign-in, sign-out, account data and VPN configs, against the RouteVPN Core API
 * (docs/api/core-api.md). Plain Kotlin: no Android types, JVM-testable. Callers run on any
 * dispatcher; network calls suspend on OkHttp's threads.
 *
 * This phone is a device of the account (`POST /devices`), registered by [prepare] soon after
 * sign-in or at the first connect (or by `POST /cards/activate` for a card sign-in) with a key pair
 * made on the phone: the private key never leaves it. The Core's device id is kept in [devices]; a
 * new sign-in forgets it. A registration that was sent is never cancelled (the Core would keep a
 * device nobody knows): it finishes in [registrations] while its caller may leave, and its result
 * is dropped if the session it was made for is over. When its answer is lost, the next try asks the
 * Core for a device with the same public key before it registers again ([CoreDeviceStore.registeringKey]).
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
    private val registrationWaitMillis: Long = REGISTRATION_WAIT_MILLIS,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val registrations: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    val state: StateFlow<SessionState> = session.state

    /** What belongs to one session. Work that started in an earlier one is dropped ([isCurrent]). */
    private class SignIn {
        /**
         * One device registration at a time (two connects must not register the phone twice). Per
         * session: a call of the last account that hangs must not hold up the next one.
         */
        val registration = Mutex()
    }

    /** Replaced under [deviceWrites] whenever a session starts or ends. */
    @Volatile
    private var current = SignIn()

    /** Identifies the current sign-in (compare with `===`), for [ConnectPreparer]'s pause. */
    val signIn: Any
        get() = current

    /** Every write to [devices] and a new key, with the check whose session it is; never held during a call. */
    private val deviceWrites = Mutex()

    /** Sign-out or account deletion is running: no new registration or prepare step starts. */
    @Volatile
    private var ending = false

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

    /**
     * [restore], unless this process already knows the session (signed in or out). If the session
     * cannot be read now, the state stays Unknown; every call that needs a session tries again first.
     */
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
     * The phone is registered with a new key pair in the same request, unless it may still have
     * devices from earlier sessions ([CoreDeviceStore.earlierKeys]): one may be this account's, so the
     * card only signs in and [deviceOrRegister] finds the device, as after an e-mail sign-in (otherwise
     * it would stay as an extra one, and at the device limit the card would get none). A card account
     * whose term has ended is signed in without a device; it renews with [redeemCard] and registers the
     * phone at the next connect.
     */
    suspend fun signInWithCard(input: String): ApiResult<AccountUser> {
        val digits = CardNumber.normalize(input)
            ?: return ApiResult.Failure(0, ErrorCodes.INVALID_CARD_FORMAT, null)
        val identity = device()
        // Without a key (the Keystore does not work now) the sign-in still does.
        val unknownPhone = phoneKey() == null && devices.earlierKeys().isEmpty()
        val publicKey = if (unknownPhone) guarded("New device key") { keys.replace() }?.publicKey?.toBase64() else null
        val body = CardActivateRequest(
            digits,
            publicKey?.let { CardDeviceRequest(identity.name, PLATFORM, identity.appVersion, it) },
        )
        // If the answer is lost, the Core may have the device: the next sign-in looks for this key.
        if (publicKey != null) deviceWrites.withLock { devices.setRegisteringKey(publicKey) }
        val answer = apiCall(json) { api.activateCard(body).data }
        val refused = answer is ApiResult.Failure && answer.status in 400..499
        if (publicKey != null && (refused || (answer is ApiResult.Success && answer.value.device == null))) {
            deviceWrites.withLock { if (devices.registeringKey() == publicKey) devices.setRegisteringKey(null) }
        }
        return answer.then { activation ->
            when (val started = startSession(activation.tokens, null)) {
                is ApiResult.Success -> {
                    val registered = activation.device
                    if (registered != null && publicKey != null) {
                        deviceWrites.withLock { devices.set(CoreDevice(registered.id, publicKey)) }
                    }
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
     * on this device is ended; the caller then removes the tunnel and other local data. Of the
     * [CoreDeviceStore.earlierKeys], those of this account go too, the ones of other accounts stay.
     */
    suspend fun deleteAccount(confirmation: String): ApiResult<Unit> {
        restoreIfNeeded()
        val user = currentUser ?: return ApiResult.Failure(0, ErrorCodes.NOT_SIGNED_IN, null)
        val body = when (user.kind) {
            AccountKind.EMAIL -> DeleteAccountRequest(password = confirmation)
            AccountKind.CARD -> DeleteAccountRequest(
                cardCode = CardNumber.normalize(confirmation)
                    ?: return ApiResult.Failure(0, ErrorCodes.INVALID_CARD_FORMAT, null),
            )
        }
        return ending {
            // Only the account itself can say which of these keys are its own, so before it is gone.
            val own = guarded("Earlier devices") { devicesWithin(devices.earlierKeys()) }.orEmpty()
            val result = apiCall(json) { api.deleteAccount(body) }
            if (result is ApiResult.Success) {
                withContext(NonCancellable) {
                    guarded("Earlier devices") { own.forEach { forgetEarlierKey(it.publicKey) } }
                    endLocally()
                }
            }
            result
        }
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
        val mine = current
        val region = RegionCode.normalize(location).takeIf { it != RegionCode.AUTO }
        var result = ensureDevice(mine).then { connect(it, region) }
        if (result.isLostDevice()) {
            // The device was removed (from the devices list, the dashboard, or by a card sign-in
            // elsewhere): register the phone again, once.
            deviceWrites.withLock { if (isCurrent(mine)) devices.clear() }
            result = ensureDevice(mine).then { connect(it, region) }
        }
        // The Core has the phone set up now: nothing left to prepare.
        if (result is ApiResult.Success) forgetPrepare(mine)
        result
    }

    /** True while the current sign-in still has to be prepared (marker set by [startSession]). */
    suspend fun prepareWanted(): Boolean {
        val id = currentUser?.id ?: return false
        return devices.prepareAccount() == id
    }

    /**
     * Has the Core set this phone up before the first connect: registers it if needed and sends
     * `POST /vpn/connect` with `prepare`. Nothing is kept of the answer; the next [vpnConfig] asks
     * again and gets the ready connection. Only while [prepareWanted]; ends the marker on success,
     * when the Core says the phone was removed (it is not registered again here) and at the device
     * limit (every try costs one of the account's 10 registrations an hour). Call it only
     * with `features.prepare_connect` on, through [ConnectPreparer].
     */
    suspend fun prepare(): PrepareOutcome {
        val mine = current
        if (!isOpen(mine) || !prepareWanted()) return PrepareOutcome.DROPPED
        val device = ensureDevice(mine, preparing = true)
        if (device !is ApiResult.Success) return notPrepared(mine, device, giveUp = device.isFinalRefusal())
        if (!isOpen(mine)) return PrepareOutcome.DROPPED
        val answer = apiCall(json) { api.connect(ConnectRequest(device.value, prepare = true)).data }
        if (answer !is ApiResult.Success || answer.value.status !in READY_OR_SOON) {
            return notPrepared(mine, answer, giveUp = answer.isLostDevice())
        }
        if (!isOpen(mine) || !prepareWanted()) return PrepareOutcome.DROPPED
        forgetPrepare(mine)
        return PrepareOutcome.DONE
    }

    /** [giveUp]: another try would only repeat this answer; the user's own connect deals with it. */
    private suspend fun notPrepared(mine: SignIn, answer: ApiResult<*>, giveUp: Boolean): PrepareOutcome {
        if (!isOpen(mine) || !prepareWanted()) return PrepareOutcome.DROPPED
        log("Prepare: failed (${(answer as? ApiResult.Failure)?.status ?: "no usable answer"})", null)
        if (!giveUp) return PrepareOutcome.FAILED
        forgetPrepare(mine)
        return PrepareOutcome.DROPPED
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
            // Clears the prepare marker too: a phone the user removed comes back only with a connect.
            if (it is ApiResult.Success) deviceWrites.withLock { if (devices.get()?.id == id) devices.clear() }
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
     * server calls failed. Waits up to [registrationWaitMillis] for a registration that was already
     * sent, and looks for the device of one whose answer has not arrived, or of earlier sessions of
     * this account, so that they are removed too. A session that cannot be read now is forgotten on the
     * phone only.
     *
     * If the phone could not be removed, only its public key is kept ([CoreDeviceStore.earlierKeys]):
     * the next sign-in to the same account finds the device by it.
     */
    suspend fun signOut() {
        withContext(NonCancellable) {
            pendingPassword = null
            restoreIfNeeded()
            ending {
                val left = guarded("Removing this phone") { removePhone() }
                if (state.value is SessionState.SignedIn) apiCall(json) { api.logout() }
                endLocally(left)
            }
        }
    }

    /**
     * Removes this phone from the account. Returns this session's public key if its device may still be
     * there (the Core did not answer or could not do it, or there is no session to ask with), or null.
     */
    private suspend fun removePhone(): String? {
        val key = phoneKey()
        if (state.value !is SessionState.SignedIn) return key
        val stored = devices.get()
        if (stored != null) return key.takeUnless { apiCall(json) { api.removeDevice(stored.id) }.isRemoved() }
        val found = devicesWithin(listOfNotNull(key) + devices.earlierKeys()) ?: return key
        var left = key?.takeIf { found.any { device -> device.publicKey == it } }
        for (device in found) {
            val removed = apiCall(json) { api.removeDevice(device.id) }
            if (removed.isRemoved()) {
                forgetEarlierKey(device.publicKey)
                if (device.publicKey == key) left = null
            } else if (!removed.isRefusedForGood()) {
                break // the others would only wait for the same failure
            }
        }
        return left
    }

    /** [devicesWith] for at most [registrationWaitMillis]; null if the Core did not say. */
    private suspend fun devicesWithin(publicKeys: List<String>): List<CoreDevice>? {
        if (publicKeys.isEmpty()) return emptyList()
        return (withTimeoutOrNull(registrationWaitMillis) { devicesWith(publicKeys) } as? ApiResult.Success)?.value
    }

    private suspend fun forgetEarlierKey(publicKey: String) = deviceWrites.withLock { devices.forgetEarlierKey(publicKey) }

    /**
     * Runs [block] with [ending] set, after a registration in flight has finished (or
     * [registrationWaitMillis] passed: a later answer is dropped).
     */
    private suspend fun <T> ending(block: suspend () -> T): T {
        ending = true
        try {
            withTimeoutOrNull(registrationWaitMillis) { current.registration.withLock { } }
            return block()
        } finally {
            ending = false
        }
    }

    /** [phoneLeft]: the public key of this phone's device if it may still be in the account. */
    private suspend fun endLocally(phoneLeft: String? = null) {
        try {
            deviceWrites.withLock {
                current = SignIn()
                devices.clear(leftKey = phoneLeft)
            }
            forgetSnapshot()
        } finally {
            session.end()
        }
    }

    /** The stored snapshot when it belongs to the signed-in account. */
    private suspend fun mine(): AccountSnapshot? {
        val id = currentUser?.id ?: return null
        return guarded("Account snapshot: read") { snapshot.get() }?.takeIf { it.accountId == id }
    }

    /** Changes the signed-in account's snapshot; nothing when signed out. */
    private suspend fun remember(change: (AccountSnapshot) -> AccountSnapshot) {
        val id = currentUser?.id ?: return
        guarded("Account snapshot: write") { snapshot.update(id, change) }
    }

    private suspend fun forgetSnapshot() {
        guarded("Account snapshot: clear") { snapshot.clear() }
    }

    /** A step nothing depends on (snapshot, prepare marker): its failure is logged (class name only) and ignored. */
    private suspend fun <T> guarded(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("$what failed", e)
        null
    }

    /**
     * Reads the profile with the new access token, then stores the session. [email] is the
     * address signed in with, for the name given at registration.
     */
    private suspend fun startSession(tokens: TokenPairDto, email: String?): ApiResult<AccountUser> {
        val profile = apiCall(json) { api.profileWith(BEARER + tokens.accessToken).data }
        if (profile !is ApiResult.Success) return profile.map { it.toAccountUser() }
        val account = profile.value.toAccountUser()
        deviceWrites.withLock {
            current = SignIn()
            // The session before may have left its device on the Core: it is found by this key.
            devices.clear(leftKey = phoneKey())
            guarded("Prepare marker: write") { devices.setPrepareAccount(account.id) }
        }
        // Another account may have used this phone (a session that ended without sign-out).
        forgetSnapshot()
        var user = session.start(tokens, account)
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

    /** [mine] is still the signed-in session. */
    private fun isCurrent(mine: SignIn) = current === mine && state.value is SessionState.SignedIn

    /** [isCurrent], and neither sign-out nor account deletion has begun: a new step may start. */
    private fun isOpen(mine: SignIn) = !ending && isCurrent(mine)

    private suspend fun forgetPrepare(mine: SignIn) {
        guarded("Prepare marker: clear") {
            deviceWrites.withLock {
                if (isCurrent(mine) && devices.prepareAccount() != null) devices.setPrepareAccount(null)
            }
        }
    }

    /**
     * This phone's device id, registering the phone with a new key pair if it has none. A cancelled
     * caller leaves at once; a registration that was not sent yet stops, one that was sent
     * finishes in [registrations] and is there for the next caller.
     */
    private suspend fun ensureDevice(mine: SignIn, preparing: Boolean = false): ApiResult<String> {
        val work = registrations.async {
            mine.registration.withLock {
                try {
                    deviceOrRegister(mine, preparing)
                } catch (e: SecretUnavailableException) {
                    log("The device key is not available now", e.cause)
                    ApiResult.UnexpectedResponse(null, e)
                }
            }
        }
        try {
            return work.await()
        } catch (e: CancellationException) {
            work.cancel()
            throw e
        }
    }

    /**
     * Holds the session's registration lock. With [preparing], a phone removed in the meantime (no
     * marker) is not registered.
     *
     * A registration whose answer was lost may have left a device on the Core, which nobody would
     * know and which would use up a slot. Its key pair is therefore kept until a definite answer:
     * the next call first looks for a device with that public key, and else registers with the same
     * key, which the Core accepts only once, ever.
     *
     * Devices this phone had before ([CoreDeviceStore.earlierKeys], or [devices] with a key that is
     * lost) are looked for in the same request, see [reuseOrRemove]. A key pair that cannot be read now
     * is not a lost one: that throws [SecretUnavailableException], and nothing has changed.
     */
    private suspend fun deviceOrRegister(mine: SignIn, preparing: Boolean): ApiResult<String> {
        if (!isOpen(mine)) return dropped
        val stored = devices.get()
        val pair = keys.current()?.publicKey?.toBase64()
        if (stored != null && stored.publicKey == pair) return ApiResult.Success(stored.id)
        if (preparing && !prepareWanted()) return dropped
        val unanswered = pair?.takeIf { it == devices.registeringKey() }
        val known = listOfNotNull(phoneKey()) + devices.earlierKeys()
        if (known.isNotEmpty()) reuseOrRemove(mine, known, stored, pair)?.let { return it }
        val identity = device()
        val publicKey = unanswered ?: deviceWrites.withLock {
            if (isOpen(mine)) keys.replace().publicKey.toBase64() else null
        } ?: return dropped
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            deviceWrites.withLock {
                if (!isOpen(mine)) return@withContext dropped
                devices.setRegisteringKey(publicKey)
            }
            val answer = apiCall(json) {
                api.registerDevice(DeviceCreateRequest(identity.name, PLATFORM, identity.appVersion, publicKey)).data
            }
            if (answer is ApiResult.Success) return@withContext keep(mine, CoreDevice(answer.value.id, publicKey))
            if (answer is ApiResult.Failure && answer.status in 400..499) {
                // The first request may have finished just after the look above.
                if (unanswered != null && answer.status == 409) {
                    reuseOrRemove(mine, listOf(unanswered), null, pair)?.let { return@withContext it }
                }
                deviceWrites.withLock { if (isCurrent(mine)) devices.setRegisteringKey(null) }
            }
            answer.map { it.id }
        }
    }

    /** Stores this phone's [device], unless the session it was registered for is over. */
    private suspend fun keep(mine: SignIn, device: CoreDevice): ApiResult<String> = deviceWrites.withLock {
        if (!isCurrent(mine)) return@withLock dropped
        devices.set(device)
        ApiResult.Success(device.id)
    }

    /**
     * Looks for the devices this phone was, or may have been, registered as with the keys [known], in
     * one request. Those that the signed-in account has: the one whose key pair the phone still has
     * ([pair] is its current public key) is taken over, the others are removed, because nobody can use
     * them any more and each uses up a slot. Null when the phone needs a (new) registration, a failure
     * if the Core cannot say or cannot remove one now (the next call tries again).
     *
     * A device of another account is not in the list, and this session could not remove it: its key
     * stays among the earlier ones. [stored] is this phone's device if its key pair is lost.
     */
    private suspend fun reuseOrRemove(
        mine: SignIn,
        known: List<String>,
        stored: CoreDevice?,
        pair: String?,
    ): ApiResult<String>? {
        val found = devicesWith(known)
        if (found !is ApiResult.Success) return found.then { dropped }
        val kept = found.value.firstOrNull { it.publicKey == pair }?.let { keep(mine, it) }
        var left: String? = null
        for (device in found.value.filter { it.publicKey != pair }) {
            if (!isOpen(mine)) return dropped
            val removed = apiCall(json) { api.removeDevice(device.id) }
            when {
                removed.isRemoved() -> forgetEarlierKey(device.publicKey)
                // Refused for good: better an extra device than a phone that can never connect again.
                removed.isRefusedForGood() -> if (device.publicKey == stored?.publicKey) left = device.publicKey
                // Not now. A phone that has its device can connect; a later session tries again.
                else -> return kept ?: removed.then { dropped }
            }
        }
        if (kept != null || stored == null) return kept
        return deviceWrites.withLock {
            if (!isCurrent(mine)) return@withLock dropped
            val prepare = devices.prepareAccount()
            devices.clear(leftKey = left)
            if (prepare != null) devices.setPrepareAccount(prepare)
            null
        }
    }

    /** The public key of the device this phone has or may have (no answer yet) in this session, or null. */
    private suspend fun phoneKey(): String? = devices.get()?.publicKey ?: devices.registeringKey()

    /** The account's active devices with one of [publicKeys]. */
    private suspend fun devicesWith(publicKeys: List<String>): ApiResult<List<CoreDevice>> =
        apiCall(json) { api.devices().data }.map { list ->
            list.mapNotNull { dto -> dto.publicKey?.takeIf { it in publicKeys }?.let { CoreDevice(dto.id, it) } }
        }

    private suspend fun connect(deviceId: String, region: String?): ApiResult<VpnConfigDto> {
        val started = apiCall(json) { api.connect(ConnectRequest(deviceId, region)).data }
        if (started is ApiResult.Failure && started.status == 403 && started.code == ErrorCodes.FORBIDDEN) {
            return ApiResult.Failure(403, ErrorCodes.REGION_NOT_ALLOWED, started.message)
        }
        return started.then { awaitActive(it) }
    }

    /**
     * Polls the connection until the server has confirmed it, for at most [pollTimeoutMillis]: the
     * first [QUICK_POLLS] times after [QUICK_POLL_MILLIS] (a node usually answers within a second),
     * then every [pollIntervalMillis].
     */
    private suspend fun awaitActive(first: ConnectionDto): ApiResult<VpnConfigDto> {
        var connection = first
        var waited = 0L
        var polls = 0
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
            val interval = if (polls < QUICK_POLLS) minOf(QUICK_POLL_MILLIS, pollIntervalMillis) else pollIntervalMillis
            val wait = minOf(interval, pollTimeoutMillis - waited)
            sleep(wait)
            waited += wait
            polls++
            when (val next = apiCall(json) { api.connection(connection.id).data }) {
                is ApiResult.Success -> connection = next.value
                else -> return next.then { ApiResult.UnexpectedResponse(null, null) }
            }
        }
    }

    /** The Core will answer the same registration the same way (invalid, device limit, key used up). */
    private fun ApiResult<*>.isFinalRefusal(): Boolean =
        this is ApiResult.Failure && (status == 400 || status == 409 || status == 422)

    /** Answer to `DELETE /devices/{id}`: the device is no longer there. */
    private fun ApiResult<*>.isRemoved(): Boolean =
        this is ApiResult.Success || (this is ApiResult.Failure && status == 404)

    /**
     * A `4xx` of the Core itself that says neither "sign in again" nor "later". An error page of
     * something before it (a proxy, a hotspot) says nothing about the device.
     */
    private fun ApiResult<*>.isRefusedForGood(): Boolean =
        this is ApiResult.Failure && status in 400..499 && status !in PASSING_4XX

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

    /** A session that could not be read before is tried again first; still unknown is a passing error. */
    private suspend inline fun <T> whenSignedIn(block: () -> ApiResult<T>): ApiResult<T> {
        restoreIfNeeded()
        return when (state.value) {
            is SessionState.SignedIn -> block()
            SessionState.SignedOut -> ApiResult.Failure(0, ErrorCodes.NOT_SIGNED_IN, null)
            SessionState.Unknown -> ApiResult.UnexpectedResponse(null, null)
        }
    }

    private fun normalizeEmail(email: String) = email.trim().lowercase(Locale.ROOT)

    companion object {
        /** `platform` of `POST /devices` and `GET /app/config`. */
        const val PLATFORM = "android"

        const val POLL_INTERVAL_MILLIS = 1_000L
        const val POLL_TIMEOUT_MILLIS = 30_000L
        const val QUICK_POLL_MILLIS = 300L
        const val QUICK_POLLS = 5

        /** How long sign-out waits for a device registration that was already sent. */
        const val REGISTRATION_WAIT_MILLIS = 5_000L

        private const val BEARER = "Bearer "
        private const val STATUS_ACTIVE = "active"
        private const val STATUS_PROVISIONING = "provisioning"

        /** A step that came too late: its session is over, or the phone was removed. */
        private val dropped = ApiResult.Failure(0, ErrorCodes.NOT_SIGNED_IN, null)

        /** Unauthenticated (the token refresh failed for now), timeout, rate limit. */
        private val PASSING_4XX = setOf(401, 408, 429)
        private val READY_OR_SOON = setOf(STATUS_ACTIVE, STATUS_PROVISIONING)
    }
}
