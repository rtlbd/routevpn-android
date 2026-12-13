/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

/** The apps the split-tunnelling screen can offer. */
fun interface AppCatalog {
    /**
     * The apps to offer, sorted by label: every app with a launcher icon, plus (with
     * [includeSystem]) the other visible apps that can use the network, plus each of [extra] (the
     * stored choices) that is installed. Never RouteVPN itself. Runs off the main thread.
     */
    suspend fun load(includeSystem: Boolean, extra: Set<String>): List<AppEntry>
}

/** What the catalog reads about one installed app; [AppCatalogRules] turns it into an [AppEntry]. */
data class InstalledApp(
    val packageName: String,
    val label: String?,
    /** `ApplicationInfo.FLAG_SYSTEM`: preinstalled (also when updated from the store). */
    val preinstalled: Boolean,
    val launchable: Boolean,
    /** Requests `INTERNET`; an app without it cannot be affected by the VPN. */
    val usesInternet: Boolean,
) {
    override fun toString(): String = "InstalledApp(launchable=$launchable, preinstalled=$preinstalled)"
}

/** Which apps the screen offers and in what order. Plain Kotlin, JVM-tested. */
object AppCatalogRules {
    /**
     * [apps] as the screen lists them: without [ownPackage] and malformed names, one entry per
     * package, apps without a launcher icon only if they use the network or are in [extra] (already
     * chosen), labels falling back to the package name, sorted by label for [locale] (then by
     * package name).
     */
    fun entries(apps: Collection<InstalledApp>, ownPackage: String, extra: Set<String>, locale: Locale): List<AppEntry> {
        val byPackage = LinkedHashMap<String, AppEntry>()
        for (app in apps) {
            val name = app.packageName
            if (name == ownPackage || !SplitTunnelRules.isValidPackageName(name)) continue
            if (!app.launchable && !app.usesInternet && name !in extra) continue
            val previous = byPackage[name]
            if (previous != null && (previous.launchable || !app.launchable)) continue
            byPackage[name] = AppEntry(
                packageName = name,
                label = app.label?.trim()?.takeIf { it.isNotEmpty() } ?: name,
                launchable = app.launchable,
                system = app.preinstalled && !app.launchable,
            )
        }
        return sorted(byPackage.values, locale)
    }

    /** By label as people read it in [locale] (case and accents ignored), then by package name. */
    fun sorted(apps: Collection<AppEntry>, locale: Locale): List<AppEntry> {
        val collator = Collator.getInstance(locale).apply { strength = Collator.SECONDARY }
        return apps.sortedWith { a, b ->
            val byLabel = collator.compare(a.label, b.label)
            if (byLabel != 0) byLabel else a.packageName.compareTo(b.packageName)
        }
    }
}

/**
 * [AppCatalog] through [PackageManager], on [io].
 *
 * Launcher apps come from `queryIntentActivities(MAIN/LAUNCHER)`, which the manifest's `<queries>`
 * entry makes visible on API 30+ (no `QUERY_ALL_PACKAGES`). The other apps come from
 * `getInstalledApplications`, which on API 30+ only returns what RouteVPN may see anyway; whatever
 * is listed is therefore visible to `VpnService.Builder` too. Never logs package names.
 */
class PackageManagerAppCatalog(
    context: Context,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AppCatalog {
    private val packageManager: PackageManager = context.applicationContext.packageManager
    private val ownPackage: String = context.packageName

    override suspend fun load(includeSystem: Boolean, extra: Set<String>): List<AppEntry> = withContext(io) {
        val launchers = LinkedHashMap<String, ApplicationInfo>()
        for (info in launcherActivities()) {
            val app = info.activityInfo?.applicationInfo ?: continue
            launchers.putIfAbsent(app.packageName, app)
        }
        val found = ArrayList<InstalledApp>(launchers.size)
        val seen = HashSet<String>(launchers.keys)
        for (app in launchers.values) found += describe(app, launchable = true, usesInternet = true)
        if (includeSystem) {
            for (app in installedApplications()) {
                if (!seen.add(app.packageName)) continue
                found += describe(app, launchable = false, usesInternet = usesInternet(app.packageName))
            }
        }
        for (name in extra) {
            if (!seen.add(name)) continue
            val app = applicationInfo(name) ?: continue
            found += describe(app, launchable = false, usesInternet = usesInternet(name))
        }
        AppCatalogRules.entries(found, ownPackage, extra, Locale.getDefault())
    }

    private fun describe(app: ApplicationInfo, launchable: Boolean, usesInternet: Boolean) = InstalledApp(
        packageName = app.packageName,
        label = try {
            app.loadLabel(packageManager).toString()
        } catch (e: RuntimeException) {
            null
        },
        preinstalled = app.flags and ApplicationInfo.FLAG_SYSTEM != 0,
        launchable = launchable,
        usesInternet = usesInternet,
    )

    private fun launcherActivities(): List<ResolveInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, 0)
            }
        } catch (e: RuntimeException) {
            emptyList()
        }
    }

    /**
     * Only for "Show system apps". On API 30+ this returns the packages RouteVPN may see (launcher
     * apps through `<queries>`, and the ones the system makes visible to everyone); it is not a
     * reason to ask for QUERY_ALL_PACKAGES.
     */
    @SuppressLint("QueryPermissionsNeeded")
    private fun installedApplications(): List<ApplicationInfo> = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstalledApplications(0)
        }
    } catch (e: RuntimeException) {
        emptyList()
    }

    private fun applicationInfo(packageName: String): ApplicationInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getApplicationInfo(packageName, 0)
        }
    } catch (e: PackageManager.NameNotFoundException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    private fun usesInternet(packageName: String): Boolean = try {
        packageManager.checkPermission(Manifest.permission.INTERNET, packageName) == PackageManager.PERMISSION_GRANTED
    } catch (e: RuntimeException) {
        false
    }
}
