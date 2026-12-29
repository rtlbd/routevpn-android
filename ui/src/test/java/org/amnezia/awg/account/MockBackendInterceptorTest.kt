/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.account.network.NetworkProfileAnswer
import org.amnezia.awg.account.network.NetworkProfileApi
import org.amnezia.awg.account.network.NetworkProfileRepository
import org.amnezia.awg.account.network.ProfileRefreshResult
import org.amnezia.awg.account.network.RefreshReason
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.appinfo.AppFeatures
import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.appinfo.AppInfoParser
import org.amnezia.awg.appinfo.AppBanner
import org.amnezia.awg.appinfo.LoginInfoParser
import org.amnezia.awg.appinfo.AppLink
import org.amnezia.awg.pages.AppPage
import org.amnezia.awg.pages.PageParser
import org.amnezia.awg.vpn.RouteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** The debug mock must follow the same contract as the Core, through the real client stack. */
class MockBackendInterceptorTest {
    private val mock = MockBackendInterceptor(latencyMillis = 0)

    private fun account(
        store: MemoryTokenStore = MemoryTokenStore(),
        keys: MemoryDeviceKeys = MemoryDeviceKeys(),
        devices: MemoryCoreDeviceStore = MemoryCoreDeviceStore(),
    ) = TestAccount("https://mock.routevpn.invalid/", store, mock, keys = keys, devices = devices)

    private suspend fun signedIn(email: String = "rahim@example.com", account: TestAccount = account()): TestAccount {
        assertTrue(account.repository.signIn(email, MockBackendInterceptor.TEST_PASSWORD) is ApiResult.Success)
        return account
    }

    private fun <T> ApiResult<T>.value(): T = (this as ApiResult.Success).value

    private fun ApiResult<*>.code(): String = (this as ApiResult.Failure).code

    @Test
    fun identify() = runBlocking {
        val repository = account().repository
        assertEquals(true, repository.identify("rahim@example.com").value().exists)
        assertEquals(false, repository.identify("unverified@example.com").value().emailVerified)
        assertEquals(false, repository.identify("new@example.com").value().exists)
        assertEquals(ErrorCodes.VALIDATION_FAILED, repository.identify("not-an-email").code())
    }

    @Test
    fun emailSignInProfileAndSubscription() = runBlocking {
        val repository = account().repository
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, repository.signIn("rahim@example.com", "wrong").code())
        assertEquals(ErrorCodes.TWO_FACTOR_ACCOUNT, repository.signIn("staff@example.com", "password123").code())
        val user = repository.signIn("rahim@example.com", "password123").value()
        assertEquals("Rahim", user.name)
        assertEquals(AccountKind.EMAIL, user.kind)
        val subscription = repository.subscription().value()
        assertTrue(subscription.active)
        assertEquals(3, subscription.deviceLimit)
        assertEquals(2, subscription.devicesUsed)
    }

    @Test
    fun expiredAccountShowsItsLastPlan() = runBlocking {
        val subscription = signedIn("expired@example.com").repository.subscription().value()
        assertFalse(subscription.active)
        assertEquals("Monthly", subscription.plan)
    }

    @Test
    fun cards() = runBlocking {
        val account = account()
        val user = account.repository.signInWithCard("4000 0000 0003").value()
        assertEquals(AccountKind.CARD, user.kind)
        assertEquals("0003", user.cardLast4)
        assertNull(user.email)
        assertEquals(account.keys.pair!!.publicKey.toBase64(), account.devices.device?.publicKey)
        // 0000 4821 7739 and 9000 0000 0004 have valid check digits.
        assertEquals(ErrorCodes.INVALID_CARD, account.repository.signInWithCard("0000 4821 7739").code())
        assertEquals(ErrorCodes.INVALID_CARD, account.repository.signInWithCard("9000 0000 0004").code())
    }

    @Test
    fun theSameCardSignsTheAccountInAgainOnANewPhone() = runBlocking {
        val first = account()
        val user = first.repository.signInWithCard("4000 0000 0003").value()
        val second = account()
        assertEquals(user.id, second.repository.signInWithCard("4000-0000-0003").value().id)
        assertEquals(1, second.repository.devices().value().size)
    }

    @Test
    fun aCardRedeemedByAnEmailAccountIsInUse() = runBlocking {
        assertTrue(signedIn().repository.redeemCard("4000 0000 0003") is ApiResult.Success)
        assertEquals(ErrorCodes.CARD_IN_USE, account().repository.signInWithCard("4000 0000 0003").code())
    }

    @Test
    fun sessionSurvivesARestart() = runBlocking {
        val store = MemoryTokenStore()
        signedIn(account = account(store))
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
        assertTrue(repository.register("new@example.com", "password1234", "Nadia") is ApiResult.Success)
        assertEquals(false, repository.identify("new@example.com").value().emailVerified)
        assertEquals(ErrorCodes.INVALID_LOGIN_CODE, repository.verifyEmail("new@example.com", "000000").code())
        val user = repository.verifyEmail("new@example.com", MockBackendInterceptor.OTP).value()
        assertEquals("the name typed at registration is set after the code", "Nadia", user?.name)
        // No plan yet: the phone cannot be registered.
        assertEquals(ErrorCodes.SUBSCRIPTION_REQUIRED, repository.vpnConfig("auto").code())
    }

    @Test
    fun forgotAndResetPassword() = runBlocking {
        val repository = account().repository
        assertTrue(repository.forgotPassword("rahim@example.com") is ApiResult.Success)
        assertEquals(ErrorCodes.INVALID_LOGIN_CODE, repository.resetPassword("rahim@example.com", "000000", "new-password").code())
        assertTrue(repository.resetPassword("rahim@example.com", MockBackendInterceptor.OTP, "new-password") is ApiResult.Success)
        assertTrue(repository.signIn("rahim@example.com", "new-password") is ApiResult.Success)
    }

    @Test
    fun locationsLeaveOutRegionsOutsideThePlan() = runBlocking {
        val codes = signedIn().repository.locations().value().map { it.code }
        assertEquals(listOf("sg", "in", "de", "us", "us-west"), codes)
    }

    @Test
    fun vpnConfigIsAValidConfigOnceThePhoneAddsItsKey() = runBlocking {
        val account = signedIn()
        val config = account.repository.vpnConfig("de").value()
        assertEquals("de", config.server.regionCode)
        assertEquals("Frankfurt", config.server.city)
        assertFalse("the server never sends a private key", config.config.contains("PrivateKey"))
        val parsed = RouteConfig.build(config.config, account.keys.pair!!.privateKey)
        assertEquals(account.keys.pair!!.privateKey, parsed.`interface`.keyPair.privateKey)
        // The second connect reuses the registered phone.
        assertTrue(account.repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(1, account.keys.replaced)
    }

    @Test
    fun vpnConfigErrors() = runBlocking {
        val repository = signedIn().repository
        assertEquals(ErrorCodes.NO_SERVER_AVAILABLE, repository.vpnConfig("us").code())
        assertEquals(ErrorCodes.REGION_NOT_ALLOWED, repository.vpnConfig("nl").code())
        assertEquals(ErrorCodes.SUBSCRIPTION_REQUIRED, signedIn("expired@example.com").repository.vpnConfig("auto").code())
    }

    @Test
    fun deviceLimitAndRemoval() = runBlocking {
        val rahim = signedIn()
        assertTrue(rahim.repository.vpnConfig("auto") is ApiResult.Success)
        val devices = rahim.repository.devices().value()
        assertEquals(3, devices.size)
        assertEquals(1, devices.count { it.current })

        // A second phone: the plan allows 3 devices.
        val other = signedIn()
        assertEquals(ErrorCodes.DEVICE_LIMIT_REACHED, other.repository.vpnConfig("auto").code())
        val seeded = other.repository.devices().value().first { !it.current && it.deviceName == "Galaxy A54" }
        assertTrue(other.repository.removeDevice(seeded.id) is ApiResult.Success)
        assertTrue(other.repository.vpnConfig("auto") is ApiResult.Success)
    }

    @Test
    fun aRemovedPhoneRegistersAgain() = runBlocking {
        val rahim = signedIn()
        assertTrue(rahim.repository.vpnConfig("auto") is ApiResult.Success)
        val mine = rahim.devices.device!!.id
        // Removed elsewhere (another phone, the dashboard).
        val other = signedIn()
        assertTrue(other.repository.removeDevice(mine) is ApiResult.Success)
        assertTrue(rahim.repository.vpnConfig("auto") is ApiResult.Success)
        assertTrue(rahim.devices.device!!.id != mine)
    }

    @Test
    fun logoutRemovesThisPhone() = runBlocking {
        val rahim = signedIn()
        assertTrue(rahim.repository.vpnConfig("auto") is ApiResult.Success)
        rahim.repository.signOut()
        assertNull(rahim.devices.device)
        assertEquals(2, signedIn().repository.devices().value().size)
    }

    @Test
    fun redeemCard() = runBlocking {
        val repository = signedIn("expired@example.com").repository
        assertEquals(ErrorCodes.INVALID_CARD, repository.redeemCard("9000 0000 0004").code())
        assertTrue(repository.redeemCard("4000 0000 0003").value().active)
        assertEquals(ErrorCodes.INVALID_CARD, repository.redeemCard("4000 0000 0003").code())
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
    }

    @Test
    fun deleteEmailAccount() = runBlocking {
        val repository = signedIn().repository
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, repository.deleteAccount("wrong").code())
        assertTrue(repository.deleteAccount("password123") is ApiResult.Success)
        assertEquals(SessionState.SignedOut, repository.state.value)
        assertEquals(false, account().repository.identify("rahim@example.com").value().exists)
    }

    @Test
    fun deleteCardAccount() = runBlocking {
        val repository = account().repository
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        // 4000 0000 0016 has a valid check digit but is not this account's card.
        assertEquals(ErrorCodes.INVALID_CARD, repository.deleteAccount("4000 0000 0016").code())
        assertTrue(repository.deleteAccount("4000 0000 0003") is ApiResult.Success)
        assertEquals(SessionState.SignedOut, repository.state.value)
    }

    @Test
    fun appConfig() = runBlocking {
        val repository = TestAccount("https://mock.routevpn.invalid/", testInterceptor = MockBackendInterceptor(latencyMillis = 0, minVersionCode = 7)).repository
        assertEquals(7, repository.appConfig().value().minVersionCode)
    }

    @Test
    fun appConfigSendsSampleLinksAndAbout() = runBlocking {
        val config = account().repository.appConfig().value()
        val info = AppInfoParser.parse(config.links, config.about)
        assertEquals(
            AppInfo(
                renewUrl = "https://example.com/renew",
                supportUrl = "https://example.com/support",
                faqUrl = "https://example.com/faq",
                privacyUrl = "https://example.com/privacy",
                termsUrl = "https://example.com/terms",
                websiteUrl = "https://example.com/",
                taglineEn = MockBackendInterceptor.SAMPLE_TAGLINE_EN,
                taglineBn = MockBackendInterceptor.SAMPLE_TAGLINE_BN,
                company = "Route Technologies",
            ),
            info,
        )
        assertEquals("every sample passes the shared rules", AppLink.entries, info.links)
        assertEquals(MockBackendInterceptor.SAMPLE_TAGLINE_BN, info.tagline(Locale("bn", "BD")))
        assertEquals(MockBackendInterceptor.SAMPLE_TAGLINE_EN, info.tagline(Locale.ENGLISH))

        val login = LoginInfoParser.parse(config.login)
        assertEquals("Maintenance tonight, 2–3 AM", login.notice?.text?.get(Locale.ENGLISH))
        assertEquals("ঈদ অফার", login.banner?.title?.get(Locale("bn", "BD")))
        assertEquals(AppBanner.Icon.MOON, login.banner?.icon)
        assertEquals("20% off when you renew", LoginInfoParser.parseHome(config.home)?.text?.get(Locale.ENGLISH))
    }

    @Test
    fun appConfigNamesThePagesItServes() = runBlocking {
        val repository = account().repository
        val versions = AppInfoParser.parse(null, null, pages = repository.appConfig().value().pages).pages
        assertEquals(AppPage.entries.toSet(), versions.keys)
        for (page in AppPage.entries) {
            val content = requireNotNull(PageParser.page(page, repository.appPage(page.key).value()))
            assertEquals(versions[page], content.version)
        }
    }

    @Test
    fun appConfigLikeAnOlderCore() = runBlocking {
        val mock = MockBackendInterceptor(latencyMillis = 0, appInfo = false)
        val repository = TestAccount("https://mock.routevpn.invalid/", testInterceptor = mock).repository
        val config = repository.appConfig().value()
        assertNull(config.links)
        assertNull(config.about)
        assertNull(config.login)
        assertNull(config.home)
        // Missing is "no pages", not "not available now" (null).
        assertEquals(JsonObject(emptyMap()), config.pages)
        assertTrue(repository.appPage("faq") is ApiResult.Failure)
        assertFalse(AppFeatures.localSwitching(config.features))
    }

    @Test
    fun appConfigOffersLocalSwitchingAndPrepare() = runBlocking {
        val features = account().repository.appConfig().value().features
        assertTrue(AppFeatures.localSwitching(features))
        assertTrue(AppFeatures.prepareConnect(features))
    }

    @Test
    fun aPreparedConnectionIsReadyForTheNextConnect() = runBlocking {
        val waits = mutableListOf<Long>()
        val devices = MemoryCoreDeviceStore()
        val account = signedIn(
            account = TestAccount("https://mock.routevpn.invalid/", testInterceptor = mock, devices = devices, sleep = { waits += it }),
        )
        assertEquals(PrepareOutcome.DONE, account.repository.prepare())
        val profile = NetworkProfileApi(account.api, ApiClientFactory.json).fetch(requireNotNull(devices.device).id, null)
        assertTrue("the fleet knows the phone", profile is NetworkProfileAnswer.Fresh)
        assertEquals("sg", account.repository.vpnConfig("auto").value().server.regionCode)
        assertTrue("active at once, nothing to wait for", waits.isEmpty())
        assertEquals("the phone was registered once", 1, account.keys.replaced)
        // Another region is a new connection, as before.
        assertEquals("de", account.repository.vpnConfig("de").value().server.regionCode)
        assertEquals(2, waits.size)
    }

    @Test
    fun networkProfileAfterTheFirstConnect() = runBlocking {
        val devices = MemoryCoreDeviceStore()
        val card = account(devices = devices)
        // A card sign-in registers the phone without connecting: no fleet address yet.
        assertTrue(card.repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        val id = requireNotNull(devices.device).id
        val api = NetworkProfileApi(card.api, ApiClientFactory.json)
        assertEquals(NetworkProfileAnswer.NotAvailable, api.fetch(id, null))

        assertTrue(card.repository.vpnConfig("auto") is ApiResult.Success)
        val fresh = api.fetch(id, null) as NetworkProfileAnswer.Fresh
        val profile = fresh.profile
        assertEquals(0, fresh.droppedServers)
        assertEquals(id, profile.deviceId)
        assertTrue(profile.address.startsWith("10.200.0."))
        assertEquals(listOf("sg", "in", "de", "us-west"), profile.regions)
        assertEquals("two Singapore servers", 2, profile.serversIn("sg").size)
        assertEquals("an Auto order that is not the list's", listOf(2, 1, 3, 5, 4), profile.servers.map { it.autoRank })
        assertTrue(profile.servers.all { it.obfuscation.map { p -> p.key }.containsAll(listOf("Jc", "S1", "H1")) })
        assertTrue("servers differ in their parameters", profile.serversIn("sg").map { it.obfuscation }.distinct().size == 2)
        assertTrue(profile.isUsableAt(System.currentTimeMillis()))

        // Deterministic: the same profile and tag again; the tag gives 304.
        val etag = requireNotNull(fresh.etag)
        assertEquals(fresh, api.fetch(id, null))
        assertEquals(NetworkProfileAnswer.NotModified, api.fetch(id, etag))
        assertEquals(NetworkProfileAnswer.NotModified, api.fetch(id, "W/$etag"))
        assertTrue(api.fetch(id, "\"other\"") is NetworkProfileAnswer.Fresh)

        // Another account's device: the same 404.
        val rahim = signedIn()
        assertEquals(NetworkProfileAnswer.NotAvailable, NetworkProfileApi(rahim.api, ApiClientFactory.json).fetch(id, null))
    }

    @Test
    fun networkProfileThroughTheRepository() = runBlocking {
        val devices = MemoryCoreDeviceStore()
        val rahim = signedIn(account = account(devices = devices))
        val deviceId = MutableStateFlow<String?>(null)
        val cache = MemoryNetworkProfileCache()
        var elapsed = 1_000_000L
        val profiles = NetworkProfileRepository(
            fetch = NetworkProfileApi(rahim.api, ApiClientFactory.json)::fetch,
            cache = cache,
            deviceId = deviceId,
            signedIn = { rahim.repository.state.value is SessionState.SignedIn },
            localSwitching = MutableStateFlow(true),
            elapsedClock = { elapsed },
        )
        assertEquals(ProfileRefreshResult.NO_DEVICE, profiles.refresh(RefreshReason.APP_START))
        assertTrue(rahim.repository.vpnConfig("sg") is ApiResult.Success)
        deviceId.value = devices.device?.id
        assertEquals(ProfileRefreshResult.UPDATED, profiles.refresh(RefreshReason.TUNNEL_CONNECTED))
        assertEquals(2, profiles.current()?.serversIn("sg")?.size)
        elapsed += 60_000
        assertEquals(ProfileRefreshResult.UNCHANGED, profiles.refresh(RefreshReason.PERIODIC))
        rahim.repository.signOut()
        assertEquals(ProfileRefreshResult.NO_DEVICE, profiles.refresh(RefreshReason.PERIODIC))
    }
}
