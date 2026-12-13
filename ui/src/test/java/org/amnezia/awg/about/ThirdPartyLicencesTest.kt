/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The bundled licences file (`res/raw/third_party_licences.txt`, shown by LicencesActivity) lists
 * every library the app declares and every Go module of the tunnel library, and has each licence
 * text exactly once. A new dependency fails here until its licence entry is added.
 */
class ThirdPartyLicencesTest {
    private val ui = listOf(File("."), File("ui")).first { File(it, "src/main/res/raw/third_party_licences.txt").isFile }.canonicalFile
    private val root = ui.parentFile
    private val licences = File(ui, "src/main/res/raw/third_party_licences.txt").readText()

    @Test
    fun everyLicenceTextIsIncludedOnce() {
        val markers = listOf(
            "Apache License\n                           Version 2.0, January 2004",
            "Permission is hereby granted, free of charge",
            "Neither the name of Google LLC nor the names of its",
            "Additional IP Rights Grant (Patents)",
            "Neither the name of Google Inc. nor the names of its",
            "Version 2, June 1991",
            "\"CLASSPATH\" EXCEPTION TO THE GPL",
            "Mozilla Public License Version 2.0\n==================================",
        )
        for (marker in markers) {
            assertEquals(marker, 1, licences.windowed(marker.length).count { it == marker })
        }
    }

    @Test
    fun everyDeclaredLibraryIsListed() {
        val catalog = catalogModules(File(root, "gradle/libs.versions.toml").readText())
        val shipped = listOf("ui/build.gradle.kts", "tunnel/build.gradle.kts").flatMap { path ->
            SHIPPED_DEPENDENCY.findAll(File(root, path).readText()).map { it.groupValues[1] }.toList()
        }
        assertTrue("no dependencies found", shipped.isNotEmpty())
        for (alias in shipped) {
            val module = requireNotNull(catalog[alias]) { "libs.$alias is not in the version catalog" }
            assertTrue("$module is missing from third_party_licences.txt", licences.contains("  $module\n"))
        }
    }

    @Test
    fun everyGoModuleIsListed() {
        val modules = GO_REQUIRE.findAll(File(root, "tunnel/tools/libwg-go/go.mod").readText())
            .map { it.groupValues[1] }
            .filter { it !in GO_NOT_SHIPPED }
            .toList()
        assertTrue("no Go modules found", modules.isNotEmpty())
        for (module in modules) {
            val listed = licences.contains("  $module\n")
            assertTrue("$module is missing from third_party_licences.txt", listed)
        }
    }

    /** Catalog alias as written after `libs.` (dots) → "group:artifact". */
    private fun catalogModules(toml: String): Map<String, String> {
        val libraries = toml.substringAfter("[libraries]").substringBefore("\n[")
        return CATALOG_ENTRY.findAll(libraries).associate { match ->
            val alias = match.groupValues[1].replace('-', '.').replace('_', '.')
            val module = match.groupValues[2].ifEmpty { match.groupValues[3] }
            alias to module
        }
    }

    private companion object {
        /** Configurations whose libraries end up in the app. */
        val SHIPPED_DEPENDENCY = Regex("""\b(?:implementation|api|runtimeOnly|coreLibraryDesugaring)\(libs\.([A-Za-z0-9_.]+)\)""")
        val CATALOG_ENTRY = Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*(?:"([^":\s]+:[^":\s]+):[^"]+"|\{\s*module\s*=\s*"([^"]+)")""")
        val GO_REQUIRE = Regex("""(?m)^\s*(?:require\s+)?([a-z0-9.-]+\.[a-z]+/[A-Za-z0-9._/-]+)\s+v\S+""")

        /** Windows-only: required by amneziawg-go's module graph, not linked into the Android library. */
        val GO_NOT_SHIPPED = setOf("golang.zx2c4.com/wintun")
    }
}
