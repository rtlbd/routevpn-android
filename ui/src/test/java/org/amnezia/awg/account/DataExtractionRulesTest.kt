/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import org.amnezia.awg.account.network.NetworkProfileStore
import org.amnezia.awg.account.store.AccountSnapshotStore
import org.amnezia.awg.vpn.RouteTunnelNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** What a backup or a phone-to-phone transfer must not take along (`res/xml/data_extraction_rules.xml`). */
class DataExtractionRulesTest {
    private val main = listOf(File("src/main"), File("ui/src/main")).first { it.isDirectory }

    private fun parse(file: File): Element = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement

    @Test
    fun accountDataStaysOnThisPhone() {
        val stores = listOf(AccountContainer.DATASTORE_NAME, AccountSnapshotStore.DATASTORE_NAME, NetworkProfileStore.DATASTORE_NAME)
        val expected = stores.map { "file:datastore/$it.preferences_pb" }.toSet() + "file:${RouteTunnelNames.NAME}.conf"
        val rules = parse(File(main, "res/xml/data_extraction_rules.xml"))
        for (way in listOf("cloud-backup", "device-transfer")) {
            val section = rules.getElementsByTagName(way).item(0) as Element
            val excludes = section.getElementsByTagName("exclude")
            val paths = (0 until excludes.length).map { excludes.item(it) as Element }
                .map { "${it.getAttribute("domain")}:${it.getAttribute("path")}" }.toSet()
            assertEquals(way, expected, paths)
            assertEquals("an include would leave out everything else", 0, section.getElementsByTagName("include").length)
        }
    }

    @Test
    fun theManifestUsesTheRulesAndKeepsBackupsOff() {
        val application = parse(File(main, "AndroidManifest.xml")).getElementsByTagName("application").item(0) as Element
        assertEquals("@xml/data_extraction_rules", application.getAttribute("android:dataExtractionRules"))
        assertEquals("false", application.getAttribute("android:allowBackup"))
        assertTrue(File(main, "res/xml/data_extraction_rules.xml").isFile)
    }
}
