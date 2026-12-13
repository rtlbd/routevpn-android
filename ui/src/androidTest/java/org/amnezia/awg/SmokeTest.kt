/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.auth.AuthActivity
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.config.Config
import org.amnezia.awg.launch.LaunchActivity
import org.amnezia.awg.settings.RouteSettingsActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream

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
     * screen and its first step (email or card number) is shown. Skipped when this build has no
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

    /** The RouteVPN settings screen (tile, logs, version) needs no session. */
    @Test
    fun settingsScreenStartsWithoutCrashing() {
        ActivityScenario.launch(RouteSettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> assertFalse(activity.isFinishing) }
        }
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
