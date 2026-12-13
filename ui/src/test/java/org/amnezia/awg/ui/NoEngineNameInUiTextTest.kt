/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Users see "RouteVPN" only: no string resource (English or Bengali) and no text or description in
 * a layout names the AmneziaWG engine. The one exception is the open-source licences file
 * (`res/raw`), which must name the components it credits. Code log tags stay "AmneziaWG/…"; the log
 * viewer shows them as "RouteVPN/…" (LogTags).
 */
class NoEngineNameInUiTextTest {
    private val res = listOf(File("src/main/res"), File("ui/src/main/res")).first { it.isDirectory }

    @Test
    fun noStringResourceNamesTheEngine() {
        val files = res.listFiles { dir -> dir.isDirectory && dir.name.startsWith("values") }.orEmpty()
            .flatMap { dir -> dir.listFiles { file -> file.name.startsWith("strings") && file.name.endsWith(".xml") }.orEmpty().toList() }
        assertTrue("no string files found", files.size >= 2)
        for (file in files) {
            val text = COMMENT.replace(file.readText(), "")
            for (value in TEXT_ELEMENT.findAll(text).map { it.groupValues[1] }) {
                assertTrue("${file.parentFile.name}/${file.name}: $value", !value.contains(ENGINE, ignoreCase = true))
            }
        }
    }

    @Test
    fun noLayoutTextNamesTheEngine() {
        val layouts = File(res, "layout").listFiles { file -> file.name.endsWith(".xml") }.orEmpty()
        assertTrue("no layouts found", layouts.isNotEmpty())
        for (file in layouts) {
            for (value in TEXT_ATTRIBUTE.findAll(file.readText()).map { it.groupValues[1] }) {
                assertTrue("layout/${file.name}: $value", !value.contains(ENGINE, ignoreCase = true))
            }
        }
    }

    private companion object {
        const val ENGINE = "AmneziaWG"
        val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
        val TEXT_ELEMENT = Regex("<(?:string|item)\\b[^>]*>(.*?)</(?:string|item)>", RegexOption.DOT_MATCHES_ALL)
        val TEXT_ATTRIBUTE = Regex("""(?:android:text|android:contentDescription|android:hint|app:title|tools:text)="([^"]*)"""")
    }
}
