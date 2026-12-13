/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Which apps the split-tunnelling screen offers, and in what order (AppCatalogRules). */
class AppCatalogRulesTest {
    private val own = "io.routedns.awg"

    private fun installed(
        name: String,
        label: String? = name.substringAfterLast('.'),
        preinstalled: Boolean = false,
        launchable: Boolean = true,
        usesInternet: Boolean = true,
    ) = InstalledApp(name, label, preinstalled, launchable, usesInternet)

    private fun entries(vararg apps: InstalledApp, extra: Set<String> = emptySet()) =
        AppCatalogRules.entries(apps.toList(), own, extra, Locale.ENGLISH)

    @Test
    fun routeVpnItselfIsNeverOffered() {
        val list = entries(installed(own, "RouteVPN"), installed("com.example.bank", "bKash"), extra = setOf(own))
        assertEquals(listOf("com.example.bank"), list.map { it.packageName })
    }

    @Test
    fun onlyAppsWithoutALauncherIconAreTaggedSystem() {
        val list = entries(
            installed("com.android.chrome", "Chrome", preinstalled = true),
            installed("com.google.android.webview", "Android System WebView", preinstalled = true, launchable = false),
            installed("com.example.keyboard", "Keyboard", preinstalled = false, launchable = false),
        ).associateBy { it.packageName }
        // Preinstalled apps people open (Chrome, YouTube) are ordinary apps.
        assertFalse(list.getValue("com.android.chrome").system)
        assertTrue(list.getValue("com.android.chrome").launchable)
        assertTrue(list.getValue("com.google.android.webview").system)
        assertFalse(list.getValue("com.google.android.webview").launchable)
        // Installed by the user, but without an icon: listed with system apps, without the tag.
        assertFalse(list.getValue("com.example.keyboard").system)
        assertFalse(list.getValue("com.example.keyboard").launchable)
    }

    @Test
    fun appsWithoutNetworkAccessAreLeftOutUnlessAlreadyChosen() {
        val overlay = installed("com.android.theme.overlay", "Overlay", preinstalled = true, launchable = false, usesInternet = false)
        assertTrue(entries(overlay).isEmpty())
        assertEquals(listOf(overlay.packageName), entries(overlay, extra = setOf(overlay.packageName)).map { it.packageName })
    }

    @Test
    fun labelsFallBackToThePackageName() {
        val list = entries(installed("com.example.blank", "  "), installed("com.example.none", null), installed("com.example.trim", " Trim "))
        assertEquals(setOf("com.example.blank", "com.example.none", "Trim"), list.map { it.label }.toSet())
    }

    @Test
    fun onePerPackageAndTheLauncherEntryWins() {
        val list = entries(
            installed("com.example.app", "App", launchable = false),
            installed("com.example.app", "App"),
            installed("com.example.app", "App", launchable = false),
        )
        assertEquals(1, list.size)
        assertTrue(list.single().launchable)
    }

    @Test
    fun malformedNamesAreLeftOut() {
        assertTrue(entries(installed("not a package", "Bad"), installed("com.example.bad=1", "Bad")).isEmpty())
    }

    @Test
    fun sortedByLabelAsPeopleReadItThenByPackage() {
        val list = entries(
            installed("com.example.w", "WhatsApp"),
            installed("com.example.c", "chrome"),
            installed("com.example.b2", "bKash"),
            installed("com.example.b1", "Bkash"),
            installed("com.example.a", "apps"),
        )
        // Case does not decide the order; the package name breaks the tie.
        assertEquals(listOf("com.example.a", "com.example.b1", "com.example.b2", "com.example.c", "com.example.w"), list.map { it.packageName })
    }
}
