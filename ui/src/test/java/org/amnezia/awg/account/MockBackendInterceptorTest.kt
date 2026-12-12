/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.vpn.RouteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The debug mock must follow the same contract as the real API, through the real client stack. */
class MockBackendInterceptorTest {
    private val mock = MockBackendInterceptor(latencyMillis = 0)

    private fun account(
        store: MemoryTokenStore = MemoryTokenStore(),
        device: DeviceIdentity = DeviceIdentity("device-1", "Pixel 8"),
        interceptor: MockBackendInterceptor = mock,
    ) = TestAccount("https://mock.routevpn.invalid/", store, interceptor, device)

    private suspend fun rahim(device: DeviceIdentity = DeviceIdentity("device-1", "Pixel 8")): AccountRepository {
        val repository = account(device = device).repository
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        return repository
    }

    private fun <T> ApiResult<T>.value(): T = (this as ApiResult.Success).value

    private fun ApiResult<*>.code(): String = (this as ApiResult.Failure).code

    @Test
    fun identify() = runBlocking {
        val repository = account().repository
        assertEquals(true, (repository.identify("rahim@example.com") as ApiResult.Success).value.exists)
        assertEquals(false, (repository.identify("new@example.com") as ApiResult.Success).value.exists)
        assertEquals(ErrorCodes.VALIDATION_ERROR, (repository.identify("not-an-email") as ApiResult.Failure).code)
    }

    @Test
    fun emailSignInAndSubscription() = runBlocking {
        val repository = account().repository
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, (repository.signIn("rahim@example.com", "wrong") as ApiResult.Failure).code)
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        assertTrue((repository.subscription() as ApiResult.Success).value.active)
    }

    @Test
    fun cards() = runBlocking {
        val repository = account().repository
        val user = (repository.signInWithCard("4000 0000 0000 0002") as ApiResult.Success).value
        assertEquals(AccountKind.CARD, user.kind)
        assertEquals("0002", user.cardLast4)
        // 0000 4821 7730 1959 and 9000 0000 0000 0001 have valid check digits.
        assertEquals(ErrorCodes.INVALID_CARD, (repository.signInWithCard("0000 4821 7730 1959") as ApiResult.Failure).code)
        assertEquals(ErrorCodes.CARD_EXPIRED, (repository.signInWithCard("9000 0000 0000 0001") as ApiResult.Failure).code)
    }

    @Test
    fun sessionSurvivesARestart() = runBlocking {
        val store = MemoryTokenStore()
        account(store).repository.signIn("rahim@example.com", "password123")
        val restarted = account(store).repository
        restarted.restore()
        assertTrue(restarted.state.value is SessionState.SignedIn)
        assertTrue(restarted.subscription() is ApiResult.Success)
        restarted.signOut()
        assertEquals(SessionState.SignedOut, restarted.state.value)
    }

    @Test
    fun registrationNeedsTheEmailCode() = runBlocking {
        val repository = account().repository
        assertEquals(ErrorCodes.VALIDATION_ERROR, repository.register("new@example.com", "short", "Nadia").code())
        assertTrue(repository.register("new@example.com", "password123", "Nadia") is ApiResult.Success)
        assertEquals(ErrorCodes.EMAIL_TAKEN, repository.register("new@example.com", "password123", "Nadia").code())

        val identify = repository.identify("new@example.com").value()
        assertTrue(identify.exists)
        assertFalse(identify.emailVerified)
        assertEquals(ErrorCodes.EMAIL_NOT_VERIFIED, repository.signIn("new@example.com", "password123").code())
        assertTrue(repository.resendOtp("new@example.com", OtpPurpose.VERIFY_EMAIL) is ApiResult.Success)
        assertEquals(ErrorCodes.INVALID_OTP, repository.verifyEmail("new@example.com", "000000").code())

        val user = repository.verifyEmail("new@example.com", MockBackendInterceptor.OTP).value()
        assertEquals("Nadia", user.name)
        assertTrue(repository.me().value().emailVerified)
        assertFalse("a new account has no plan", repository.subscription().value().active)
        assertEquals(ErrorCodes.NO_SUBSCRIPTION, repository.vpnConfig("auto", TEST_PUBLIC_KEY).code())
    }

    @Test
    fun seededUnverifiedAccount() = runBlocking {
        val repository = account().repository
        assertFalse(repository.identify("unverified@example.com").value().emailVerified)
        assertEquals(ErrorCodes.EMAIL_NOT_VERIFIED, repository.signIn("unverified@example.com", "password123").code())
    }

    @Test
    fun forgotAndResetPassword() = runBlocking {
        val repository = account().repository
        assertTrue(repository.forgotPassword("rahim@example.com") is ApiResult.Success)
        assertEquals(ErrorCodes.INVALID_OTP, repository.resetPassword("rahim@example.com", "111111", "new-password").code())
        assertTrue(repository.resetPassword("rahim@example.com", MockBackendInterceptor.OTP, "new-password") is ApiResult.Success)
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, repository.signIn("rahim@example.com", "password123").code())
        assertTrue(repository.signIn("rahim@example.com", "new-password") is ApiResult.Success)
    }

    @Test
    fun locations() = runBlocking {
        val codes = rahim().locations().value().map { it.countryCode }
        assertEquals(listOf("SG", "IN", "DE", "NL", "US"), codes)
    }

    @Test
    fun vpnConfigIsAValidConfigOnceTheDeviceAddsItsKey() = runBlocking {
        val repository = rahim()
        val keys = KeyPair()
        val dto = repository.vpnConfig("auto", keys.publicKey.toBase64()).value()
        assertEquals("SG", dto.server.countryCode)
        assertFalse("the server never sends a private key", dto.config.contains("PrivateKey", ignoreCase = true))

        val config = RouteConfig.build(dto.config, keys.privateKey)
        assertEquals(keys.publicKey, config.`interface`.keyPair.publicKey)
        val peer = config.peers.single()
        assertEquals("203.0.113.1", peer.endpoint.get().host)
        assertEquals(51820, peer.endpoint.get().port)
        assertTrue(peer.preSharedKey.isPresent)

        // Same device again: same address, no new device entry.
        val again = repository.vpnConfig("DE", keys.publicKey.toBase64()).value()
        assertEquals("DE", again.server.countryCode)
        val address = Regex("Address = (\\S+)/32")
        assertEquals(address.find(dto.config)?.value, address.find(again.config)?.value)
        assertEquals(3, repository.devices().value().size)
    }

    @Test
    fun vpnConfigErrors() = runBlocking {
        val repository = rahim()
        assertEquals(ErrorCodes.NO_SERVER_AVAILABLE, repository.vpnConfig("US", TEST_PUBLIC_KEY).code())
        assertEquals(ErrorCodes.COUNTRY_NOT_AVAILABLE, repository.vpnConfig("XX", TEST_PUBLIC_KEY).code())
        assertEquals(ErrorCodes.VALIDATION_ERROR, repository.vpnConfig("auto", "not-a-key").code())

        val expired = account().repository
        expired.signIn("expired@example.com", "password123")
        assertFalse(expired.subscription().value().active)
        assertEquals(ErrorCodes.SUBSCRIPTION_EXPIRED, expired.vpnConfig("auto", TEST_PUBLIC_KEY).code())
    }

    @Test
    fun deviceLimitAndRemoval() = runBlocking {
        val phone = rahim()
        assertTrue(phone.vpnConfig("auto", TEST_PUBLIC_KEY) is ApiResult.Success)
        val devices = phone.devices().value()
        assertEquals(3, devices.size)
        assertEquals("Pixel 8", devices.single { it.current }.deviceName)
        assertEquals(3, phone.subscription().value().devicesUsed)

        val tablet = rahim(DeviceIdentity("device-2", "Galaxy Tab"))
        assertEquals(ErrorCodes.DEVICE_LIMIT_REACHED, tablet.vpnConfig("auto", TEST_PUBLIC_KEY).code())
        val old = tablet.devices().value().first { !it.current && it.deviceName != "Pixel 8" }
        assertTrue(tablet.removeDevice(old.id) is ApiResult.Success)
        assertFalse(tablet.removeDevice(old.id) is ApiResult.Success)
        assertTrue(tablet.vpnConfig("auto", TEST_PUBLIC_KEY) is ApiResult.Success)
    }

    @Test
    fun logoutRemovesThisDevice() = runBlocking {
        val phone = rahim()
        phone.vpnConfig("auto", TEST_PUBLIC_KEY)
        phone.signOut()
        val other = rahim(DeviceIdentity("device-2", "Galaxy Tab"))
        assertEquals(2, other.devices().value().size)
    }

    @Test
    fun redeemCard() = runBlocking {
        val repository = rahim()
        val before = repository.subscription().value().expiresAt
        val after = repository.redeemCard("4000 0000 0000 0010").value()
        assertTrue(after.active)
        assertTrue(after.expiresAt!! > before!!)
        assertEquals(ErrorCodes.CARD_ALREADY_USED, repository.redeemCard("4000 0000 0000 0010").code())
        assertEquals(ErrorCodes.CARD_ALREADY_USED, repository.redeemCard("9000 0000 0000 0001").code())
        assertEquals(ErrorCodes.INVALID_CARD, repository.redeemCard("0000 4821 7730 1959").code())
    }

    @Test
    fun deleteEmailAccount() = runBlocking {
        val repository = rahim()
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, repository.deleteAccount("wrong").code())
        assertTrue(repository.state.value is SessionState.SignedIn)
        assertTrue(repository.deleteAccount("password123") is ApiResult.Success)
        assertEquals(SessionState.SignedOut, repository.state.value)
        assertFalse(repository.identify("rahim@example.com").value().exists)
    }

    @Test
    fun deleteCardAccount() = runBlocking {
        val repository = account().repository
        repository.signInWithCard("4000 0000 0000 0002")
        assertEquals("card-30", repository.subscription().value().plan)
        assertEquals("0002", repository.me().value().cardLast4)
        assertEquals(ErrorCodes.INVALID_CARD, repository.deleteAccount("4000 0000 0000 0010").code())
        assertTrue(repository.deleteAccount("4000 0000 0000 0002") is ApiResult.Success)
    }

    @Test
    fun appConfig() = runBlocking {
        assertEquals(0, account().repository.appConfig().value().minVersionCode)
        val forced = account(interceptor = MockBackendInterceptor(latencyMillis = 0, minVersionCode = 99))
        assertEquals(99, forced.repository.appConfig().value().minVersionCode)
    }
}
