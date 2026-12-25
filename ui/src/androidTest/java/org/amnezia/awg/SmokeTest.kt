/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.amnezia.awg.about.AboutActivity
import org.amnezia.awg.about.LicencesActivity
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.appinfo.AppBanner
import org.amnezia.awg.appinfo.LocalText
import org.amnezia.awg.auth.AuthActivity
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.config.Config
import org.amnezia.awg.databinding.ActivityAccountBinding
import org.amnezia.awg.databinding.ActivityVpnBinding
import org.amnezia.awg.databinding.MainTabsBinding
import org.amnezia.awg.launch.LaunchActivity
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.pages.AppPage
import org.amnezia.awg.pages.PageActivity
import org.amnezia.awg.settings.RouteSettingsActivity
import org.amnezia.awg.dns.DnsActivity
import org.amnezia.awg.dns.DnsServerSheet
import org.amnezia.awg.dns.DnsSetting
import org.amnezia.awg.dns.EngineDnsChannel
import org.amnezia.awg.splittunnel.SplitTunnelActivity
import org.amnezia.awg.splittunnel.SplitTunnelMode
import org.amnezia.awg.ui.BannerCard
import org.amnezia.awg.ui.MainTab
import org.amnezia.awg.ui.setUp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Runs on a real Android runtime (emulator or device) so that problems which only show up on a
 * given API level are caught: native library loading, desugared Java APIs and activity start-up.
 * It does not bring a tunnel up.
 */
@RunWith(AndroidJUnit4::class)
class SmokeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun parse(text: String) = Config.parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))

    @Test
    fun installedWithTheRebrandedApplicationId() {
        assertTrue(context.packageName, context.packageName.startsWith("io.routedns.awg"))
    }

    @Test
    fun nativeLibraryLoadsAndReportsAVersion() {
        // The constructor loads libwg-go.so; getVersion() calls into the Go runtime.
        val version = GoBackend(context).version
        assertFalse("empty Go backend version", version.isNullOrBlank())
    }

    @Test
    fun configParsesAndSerializesOnDevice() {
        val config = parse(VALID_CONFIG)
        val userspace = config.toAwgUserspaceString()
        assertTrue(userspace, userspace.contains("jc=4"))
        assertTrue(userspace, userspace.contains("persistent_keepalive_interval=25"))
        assertTrue(config.toAwgQuickString().contains("Jc = 4"))
    }

    @Test
    fun invalidKeepaliveIsRejected() {
        try {
            parse(VALID_CONFIG.replace("PersistentKeepalive = 25", "PersistentKeepalive = 0L"))
            fail("PersistentKeepalive = 0L must be rejected")
        } catch (e: BadConfigException) {
            assertEquals(BadConfigException.Reason.INVALID_NUMBER, e.reason)
        }
    }

    @Test
    fun launcherOpensTheLaunchScreen() {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        assertEquals(LaunchActivity::class.java.name, intent?.component?.className)
    }

    /**
     * Debug build with the mock API and no stored session: the launcher routes to the login
     * screen, its first step (email or card number) is shown and "Sign up" opens the form. Skipped when this build has no
     * RouteVPN API or a session is stored (then the launcher opens the VPN screen instead).
     */
    @Test
    fun launchScreenOpensLoginWhenSignedOut() {
        val account = Application.getAccount()
        assumeTrue("this build has no RouteVPN API", account.isAvailable)
        runBlocking { account.repository.restoreIfNeeded() }
        assumeTrue("a session is stored", account.repository.state.value is SessionState.SignedOut)

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(AuthActivity::class.java.name, null, false)
        try {
            val launch = Intent(context, LaunchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            val auth: Activity = requireNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 20_000)) {
                "the login screen did not open"
            }
            assertTrue("the email / card number field is not shown", waitUntil { auth.findViewById<View>(R.id.identify_input)?.isShown == true })
            if (BuildConfig.API_BASE_URL.isEmpty() && auth.resources.getBoolean(R.bool.auth_login_notices)) {
                // The debug mock sends both.
                assertTrue("the notice is not shown", waitUntil { auth.findViewById<View>(R.id.login_notice)?.isShown == true })
                assertTrue("the banner is not shown", waitUntil { auth.findViewById<View>(R.id.login_banner)?.isShown == true })
            }
            instrumentation.runOnMainSync { auth.findViewById<View>(R.id.identify_sign_up).performClick() }
            assertTrue("Sign up does not open the registration form", waitUntil { auth.findViewById<View>(R.id.register_email_input)?.isShown == true })
            if (BuildConfig.API_BASE_URL.isEmpty()) {
                // The debug mock has both pages written.
                assertTrue("the terms line is not shown", waitUntil { auth.findViewById<View>(R.id.register_legal)?.isShown == true })
            }
            instrumentation.runOnMainSync { auth.finish() }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    /** Polls [condition] on the main thread for up to [timeoutMillis]. */
    private fun waitUntil(timeoutMillis: Long = 10_000, condition: () -> Boolean): Boolean {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            var result = false
            instrumentation.runOnMainSync { result = condition() }
            if (result) return true
            Thread.sleep(200)
        }
        return false
    }

    /** A long press on the Quick Settings tile (QS_TILE_PREFERENCES) opens the launch screen. */
    @Test
    fun tileLongPressOpensTheLaunchScreen() {
        val intent = Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES").setPackage(context.packageName)
        @Suppress("DEPRECATION")
        val targets = context.packageManager.queryIntentActivities(intent, 0).map { it.activityInfo.name }
        assertEquals(listOf(LaunchActivity::class.java.name), targets)
    }

    /**
     * The RouteVPN settings screen (tile, logs) needs no session, and shows no version and no
     * engine name: the app version is at the bottom of the menu only. Split tunnelling is in the menu.
     */
    @Test
    fun settingsScreenStartsWithoutCrashing() {
        ActivityScenario.launch(RouteSettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
                val texts = texts(activity.window.decorView)
                assertTrue(texts.toString(), texts.isNotEmpty())
                assertFalse(texts.toString(), texts.any { it.contains(BuildConfig.VERSION_NAME) })
                assertFalse(texts.toString(), texts.any { it.contains("AmneziaWG", ignoreCase = true) })
                assertFalse(texts.toString(), activity.getString(R.string.split_tunnel_title) in texts)
            }
        }
    }

    /**
     * The split-tunnelling screen opens without a session and, with split tunnelling on, lists at
     * least one app (launcher apps are visible through the manifest's <queries> entry). The stored
     * setting is put back afterwards; nothing is applied (the test writes the store directly).
     */
    @Test
    fun splitTunnelScreenListsApps() {
        val store = Application.getAccount().splitTunnel.store
        val original = runBlocking { store.get() }
        try {
            runBlocking { store.update { it.copy(enabled = true, mode = SplitTunnelMode.EXCLUDE) } }
            ActivityScenario.launch(SplitTunnelActivity::class.java).use { scenario ->
                assertTrue("no app is listed", scenario.waitFor(20_000) { it.findViewById<View>(R.id.split_app_label)?.isShown == true })
                scenario.onActivity { activity -> assertTrue(activity.findViewById<View>(R.id.split_mode_card).isShown) }
            }
        } finally {
            runBlocking { store.update { original } }
        }
    }

    /** The DNS screen opens without a session; "Add DNS" opens the sheet, whose server is saved and chosen. */
    @Test
    fun dnsScreenAddsAServer() {
        val store = Application.getAccount().dns.store
        val original = runBlocking { store.get() }
        try {
            runBlocking { store.set(DnsSetting()) }
            ActivityScenario.launch(DnsActivity::class.java).use { scenario ->
                assertTrue("no choice is selected", scenario.waitFor(10_000) { it.findViewById<View>(R.id.dns_default).isSelected })
                scenario.onActivity { it.findViewById<View>(R.id.dns_add).performClick() }
                fun sheet(activity: DnsActivity) =
                    activity.supportFragmentManager.fragments.filterIsInstance<DnsServerSheet>().firstOrNull()?.view
                assertTrue("no sheet", scenario.waitFor(10_000) { sheet(it)?.isShown == true })
                scenario.onActivity { activity ->
                    val sheet = checkNotNull(sheet(activity))
                    val save = sheet.findViewById<View>(R.id.dns_save)
                    assertFalse(save.isEnabled)
                    sheet.findViewById<TextView>(R.id.dns_primary_input).text = "https://dns.example.net/dns-query"
                    assertTrue(save.isEnabled)
                    save.performClick()
                }
                assertTrue("not listed", scenario.waitFor(10_000) { it.findViewById<ViewGroup>(R.id.dns_custom_list).childCount == 1 })
                assertTrue("not stored", scenario.waitFor(10_000) { runBlocking { store.get() }.selectedCustom?.name == "dns.example.net" })
            }
        } finally {
            runBlocking { store.set(original) }
        }
    }

    /** The engine library has the DNS hook, and what is written to its socket is accepted. */
    @Test
    fun engineOpensTheDnsSocket() = runBlocking {
        val channel = EngineDnsChannel.open()
        channel.send(ByteArray(32))
    }

    /**
     * The menu is titled "Menu" (English resources), has the Split tunnelling row and the bottom
     * bar. Checked on the inflated layout, so no session is needed (with none, the live screen
     * would open login at once).
     */
    @Test
    fun menuScreenIsTitledMenu() {
        val english = englishThemedContext()
        assertEquals("Menu", english.getString(R.string.account_menu_title))
        var title: CharSequence? = null
        var selected: List<Boolean> = emptyList()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val binding = ActivityAccountBinding.inflate(LayoutInflater.from(english))
            title = binding.accountToolbar.title
            assertNotNull(binding.accountSplitRow.menuRowValue)
            binding.accountTabs.setUp(MainTab.MENU) {}
            selected = tabs(binding.accountTabs)
        }
        assertEquals("Menu", title?.toString())
        assertEquals(listOf(false, false, true), selected)
    }

    /** The VPN screen's layout inflates on this API level, and its bottom bar reports the taps. */
    @Test
    fun vpnScreenLayoutHasTheBottomBar() {
        val english = englishThemedContext()
        val tapped = mutableListOf<MainTab>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val binding = ActivityVpnBinding.inflate(LayoutInflater.from(english))
            binding.vpnTabs.setUp(MainTab.HOME) { tapped += it }
            assertEquals(listOf(true, false, false), tabs(binding.vpnTabs))
            assertEquals("Locations", binding.vpnTabs.mainTabLocations.mainTabLabel.text.toString())
            binding.vpnTabs.mainTabHome.root.performClick() // Already here: nothing.
            binding.vpnTabs.mainTabLocations.root.performClick()
            binding.vpnTabs.mainTabMenu.root.performClick()
        }
        assertEquals(listOf(MainTab.LOCATIONS, MainTab.MENU), tapped)
    }

    /** The banner below the plan is gone until there is one; it is drawn with a flag and a 48 dp close button. */
    @Test
    fun vpnScreenLayoutHasTheBanner() {
        val english = englishThemedContext()
        val news = AppBanner(AppBanner.Style.NEWS, AppBanner.Icon.FLAG, "JP", LocalText("Japan is live", null), null)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val binding = ActivityVpnBinding.inflate(LayoutInflater.from(english))
            assertEquals(View.GONE, binding.vpnBanner.visibility)
            val card = with(binding) { BannerCard(vpnBanner, vpnBannerTitle, vpnBannerText, vpnBannerIcon, vpnBannerFlag) {} }
            card.draw(news, Locale("bn", "BD"))
            assertEquals("the other language", "Japan is live", binding.vpnBannerTitle.text.toString())
            assertEquals("no second line", View.GONE, binding.vpnBannerText.visibility)
            assertEquals(View.VISIBLE, binding.vpnBannerFlag.visibility)
            assertEquals(View.GONE, binding.vpnBannerIcon.visibility)
            assertFalse("no link", binding.vpnBanner.isClickable)
            card.draw(news.copy(url = "https://example.com/"), Locale.ENGLISH)
            assertTrue(binding.vpnBanner.isClickable)

            assertEquals("Close this message", binding.vpnBannerClose.contentDescription.toString())
            val size = (48 * english.resources.displayMetrics.density).toInt()
            assertTrue(binding.vpnBannerClose.layoutParams.width >= size && binding.vpnBannerClose.layoutParams.height >= size)
        }
    }

    private fun englishThemedContext(): Context {
        val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.ENGLISH) }
        return ContextThemeWrapper(context.createConfigurationContext(configuration), R.style.Theme_RouteVPN)
    }

    private fun tabs(bar: MainTabsBinding) =
        listOf(bar.mainTabHome, bar.mainTabLocations, bar.mainTabMenu).map { it.root.isSelected }

    /** About RouteVPN opens without a session (it shows stored links only) and has no version. */
    @Test
    fun aboutScreenOpens() {
        ActivityScenario.launch(AboutActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> assertFalse(activity.isFinishing) }
            assertTrue("the licences row is not shown", scenario.waitFor { it.findViewById<View>(R.id.about_licences_row)?.isShown == true })
            assertTrue("no copyright line", scenario.waitFor { activity -> texts(activity.window.decorView).any { it.startsWith("©") } })
            scenario.onActivity { activity ->
                val texts = texts(activity.window.decorView)
                assertFalse(texts.toString(), texts.any { it.contains(BuildConfig.VERSION_NAME) })
            }
        }
    }

    /** The open-source licences screen reads the bundled file and lists its paragraphs. */
    @Test
    fun licencesScreenShowsTheBundledFile() {
        val text = context.resources.openRawResource(R.raw.third_party_licences).bufferedReader().use { it.readText() }
        assertTrue(text.contains("Apache License"))
        assertTrue(text.contains("GNU GENERAL PUBLIC LICENSE"))
        ActivityScenario.launch(LicencesActivity::class.java).use { scenario ->
            assertTrue("the licences list stayed empty", scenario.waitFor { it.findViewById<ViewGroup>(R.id.licences_list).childCount > 0 })
        }
    }

    /**
     * The FAQ opens without a session: a stored copy or, in a build with the debug mock, the
     * mock's page; its first question is open. Without an answer it offers to try again.
     */
    @Test
    fun faqShowsQuestionsOrRetry() {
        val intent = Intent(context, PageActivity::class.java).putExtra(Navigation.EXTRA_PAGE, AppPage.FAQ.key)
        ActivityScenario.launch<PageActivity>(intent).use { scenario ->
            assertTrue(
                "neither the questions nor the error is shown",
                scenario.waitFor(30_000) {
                    it.findViewById<ViewGroup>(R.id.page_list).childCount > 0 || it.findViewById<View>(R.id.page_error_retry).isShown
                },
            )
            if (BuildConfig.API_BASE_URL.isEmpty()) {
                scenario.onActivity { assertTrue(it.findViewById<View>(R.id.page_question_answer).isShown) }
            }
        }
    }

    /** Every text shown under [view] (TextViews, including toolbar titles). */
    private fun texts(view: View): List<String> = when (view) {
        is TextView -> if (view.isShown) listOf(view.text.toString()) else emptyList()
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    /** Polls [condition] on the activity (main thread) for up to [timeoutMillis]. */
    private fun <A : Activity> ActivityScenario<A>.waitFor(timeoutMillis: Long = 10_000, condition: (A) -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            var result = false
            onActivity { result = condition(it) }
            if (result) return true
            Thread.sleep(200)
        }
        return false
    }

    /** The classic tunnel list and the QR scanner are gone: no camera permission is requested. */
    @Test
    fun noCameraPermission() {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val requested = info.requestedPermissions.orEmpty().toList()
        assertFalse(requested.toString(), requested.contains(Manifest.permission.CAMERA))
    }

    /** The exported remote-control receiver (SET_TUNNEL_UP/DOWN) and its permission are gone. */
    @Test
    fun noRemoteControlReceiver() {
        val pm = context.packageManager
        for (action in listOf("org.amnezia.awg.action.SET_TUNNEL_UP", "org.amnezia.awg.action.SET_TUNNEL_DOWN")) {
            @Suppress("DEPRECATION")
            val receivers = pm.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            assertTrue("$action still has a receiver", receivers.isEmpty())
        }
        try {
            pm.getPermissionInfo("${context.packageName}.permission.CONTROL_TUNNELS", 0)
            fail("the CONTROL_TUNNELS permission is still declared")
        } catch (expected: PackageManager.NameNotFoundException) {
            // Not declared: as intended.
        }
    }

    private companion object {
        const val VALID_CONFIG = """
[Interface]
Address = 192.0.2.2/32
DNS = 192.0.2.0
PrivateKey = TFlmmEUC7V7VtiDYLKsbP5rySTKLIZq1yn8lMqK83wo=
Jc = 4
Jmin = 40
Jmax = 70
[Peer]
AllowedIPs = 0.0.0.0/0
Endpoint = 192.0.2.1:51820
PersistentKeepalive = 25
PublicKey = vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg=
"""
    }
}
