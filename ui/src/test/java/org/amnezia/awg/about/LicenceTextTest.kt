/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LicenceTextTest {
    @Test
    fun splitsOnBlankLinesAndKeepsShortLines() {
        val text = "Title\nsecond line\n\n\n  indented\n    more\n \t \nlast   \n"
        assertEquals(listOf("Title\nsecond line", "indented\n  more", "last"), LicenceText.paragraphs(text))
    }

    @Test
    fun windowsLineEndingsAndEmptyInput() {
        assertEquals(listOf("a\nb", "c"), LicenceText.paragraphs("a\r\nb\r\n\r\nc"))
        assertEquals(emptyList<String>(), LicenceText.paragraphs(""))
        assertEquals(emptyList<String>(), LicenceText.paragraphs("\n \n\n"))
    }

    @Test
    fun apacheParagraphsBecomeOneLine() {
        val text = """
      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.
        """.trimIndent().prependIndent("   ")
        assertEquals(
            listOf(
                "\"License\" shall mean the terms and conditions for use, reproduction, and distribution as defined by " +
                    "Sections 1 through 9 of this document.",
                "2. Grant of Copyright License. Subject to the terms and conditions of this License, each Contributor " +
                    "hereby grants to You a perpetual, worldwide, non-exclusive, no-charge, royalty-free, irrevocable " +
                    "copyright license to reproduce, prepare Derivative Works of, publicly display, publicly perform, " +
                    "sublicense, and distribute the Work and such Derivative Works in Source or Object form.",
            ),
            LicenceText.paragraphs(text),
        )
    }

    @Test
    fun componentListsStayLineByLine() {
        val androidx = """
AndroidX (Android Jetpack) libraries
https://developer.android.com/jetpack/androidx
  androidx.activity:activity
  androidx.lifecycle:lifecycle-viewmodel-savedstate-android
  androidx.resourceinspection:resourceinspection-annotation
  androidx.viewpager:viewpager
        """.trim()
        val tools = """
amneziawg-tools (the programs libwg.so and libwg-quick.so in this app)
https://github.com/amnezia-vpn/amneziawg-tools
Copyright (C) 2015-2021 Jason A. Donenfeld <Jason@zx2c4.com>. All Rights Reserved.
Copyright (C) 2015-2020 Jason A. Donenfeld <Jason@zx2c4.com>. All Rights Reserved.
Copyright (C) 2016-2017 INRIA and Microsoft Corporation.
        """.trim()
        val go = """
Go extension modules
https://go.googlesource.com/
  golang.org/x/crypto
  golang.org/x/sys
Copyright 2009 The Go Authors.
        """.trim()
        assertEquals(listOf(androidx, tools, go), LicenceText.paragraphs("$androidx\n\n$tools\n\n$go\n"))
    }

    @Test
    fun indentedFirstLinesListItemsAndBoxes() {
        val gpl = """
  The licenses for most software are designed to take away your
freedom to share and change it.  By contrast, the GNU General Public
License is intended to guarantee your freedom to share and change free
software.
        """.trimIndent().trimStart('\n')
        val bsd = """
   * Redistributions in binary form must reproduce the above
copyright notice, this list of conditions and the following disclaimer
in the documentation and/or other materials provided with the
distribution.
   * Neither the name of Google LLC nor the names of its
contributors may be used to endorse or promote products derived from
this software without specific prior written permission.
        """.trim('\n', ' ').let { "   $it" }
        val box = """
************************************************************************
*  6. Disclaimer of Warranty                                           *
*  Covered Software is provided under this License on an "as is"       *
*  basis, without warranty of any kind, either expressed, implied, or  *
************************************************************************
        """.trim()
        assertEquals(
            listOf(
                "The licenses for most software are designed to take away your freedom to share and change it.  " +
                    "By contrast, the GNU General Public License is intended to guarantee your freedom to share and " +
                    "change free software.",
                "* Redistributions in binary form must reproduce the above copyright notice, this list of conditions " +
                    "and the following disclaimer in the documentation and/or other materials provided with the " +
                    "distribution.\n" +
                    "* Neither the name of Google LLC nor the names of its contributors may be used to endorse or " +
                    "promote products derived from this software without specific prior written permission.",
                box.lines().joinToString("\n") { it.trimEnd() },
            ),
            LicenceText.paragraphs("$gpl\n\n$bsd\n\n$box"),
        )
    }

    /** The bundled file: only whitespace changes, and the long licence texts are no longer cut into 80-column lines. */
    @Test
    fun bundledFileKeepsEveryWord() {
        val ui = listOf(File("."), File("ui")).first { File(it, "src/main/res/raw/third_party_licences.txt").isFile }
        val text = File(ui, "src/main/res/raw/third_party_licences.txt").readText()
        val paragraphs = LicenceText.paragraphs(text)

        val words = Regex("""\s+""")
        assertEquals(text.trim().split(words), paragraphs.joinToString("\n\n").trim().split(words))
        val apache = paragraphs.single { it.startsWith("\"Legal Entity\" shall mean") }
        assertTrue(apache, '\n' !in apache && apache.endsWith("beneficial ownership of such entity."))
        val mit = paragraphs.single { it.startsWith("Permission is hereby granted") }
        assertTrue(mit, '\n' !in mit)
        assertTrue(paragraphs.any { it.startsWith("AndroidX (Android Jetpack) libraries\nhttps://developer.android.com/jetpack/androidx\n  androidx.activity:activity\n") })
    }
}
