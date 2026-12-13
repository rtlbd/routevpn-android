/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

/**
 * Prepares the bundled licences file (`res/raw/third_party_licences.txt`) for a phone screen.
 * JVM-tested.
 *
 * The licence texts are hard-wrapped at about 72 to 80 columns, while a phone line holds far fewer
 * characters, so each source line would wrap into a full line and a short stub. Wrapped prose is
 * therefore joined back into one line per paragraph or list item and the screen wraps it. Lines
 * that end on purpose stay as they are: short lines (headings, signatures), list items, URLs,
 * copyright notices, package names and rule lines. Only whitespace changes, never the words.
 */
object LicenceText {
    /** A line at least this long (indentation included) is wrapped prose: it continues on the next line. */
    private const val WRAPPED = 60

    /** A shorter line from this length continues when the next line starts in lower case ("... the names of its" / "contributors ..."). */
    private const val WRAPPED_BEFORE_LOWER_CASE = 45

    /** "*", "-", "•", "a)", "(a)", "(iii)", "1.", "1.1." followed by a space: a list item or numbered heading starts. */
    private val LIST_ITEM = Regex("""^(?:[*\-•+]|\(?[0-9A-Za-z]{1,3}\)|\d+(?:\.\d+)*\.)(?:\s|$)""")

    /** "-----", "=====", "*****": underlines and box edges. */
    private val RULE = Regex("""^[-=*_~#]{3,}$""")

    private val URL = Regex("""^(?:https?://|www\.)""")

    /** "Copyright (C) 2017", "Copyright © 2016", "Copyright 2009": a copyright notice. */
    private val COPYRIGHT = Regex("""Copyright\s*(?:\([Cc]\)|©|\d)""")

    /** A package or module name on its own: "androidx.core:core", "golang.org/x/crypto". */
    private val MODULE = Regex("""^[\w.-]+(?::[\w.-]+|(?:/[\w.-]+)+)$""")

    /**
     * The paragraphs of [text] (separated by one or more blank lines), in order, with wrapped
     * prose joined into single lines and the paragraph's common leading indentation removed.
     * Lines that stay separate keep their indentation relative to the paragraph (the package lists
     * stay indented under their component). Trailing spaces are removed.
     */
    fun paragraphs(text: String): List<String> = blocks(text).map(::reflow)

    private fun blocks(text: String): List<List<String>> {
        val blocks = mutableListOf<List<String>>()
        val current = mutableListOf<String>()
        for (line in text.lines()) {
            val trimmed = line.trimEnd()
            if (trimmed.isEmpty()) {
                if (current.isNotEmpty()) blocks += current.toList()
                current.clear()
            } else {
                current += trimmed
            }
        }
        if (current.isNotEmpty()) blocks += current.toList()
        return blocks
    }

    private fun reflow(lines: List<String>): String {
        val joined = mutableListOf(lines.first())
        for (i in 1 until lines.size) {
            if (continues(lines[i - 1], lines[i])) {
                joined[joined.lastIndex] = joined.last() + " " + lines[i].trim()
            } else {
                joined += lines[i]
            }
        }
        val common = joined.minOf(::indentation)
        return joined.joinToString("\n") { it.substring(common) }
    }

    /** Whether source [line] was wrapped, so that [next] continues its sentence. */
    private fun continues(line: String, next: String): Boolean {
        if (standsAlone(line) || standsAlone(next) || LIST_ITEM.containsMatchIn(next.trim())) return false
        return line.length >= WRAPPED ||
            (line.length >= WRAPPED_BEFORE_LOWER_CASE && next.trim().first().isLowerCase())
    }

    /** A line that is never joined to its neighbours. */
    private fun standsAlone(line: String): Boolean {
        val text = line.trim()
        return RULE.matches(text) ||
            URL.containsMatchIn(text) ||
            text.startsWith("©") ||
            COPYRIGHT.containsMatchIn(text) ||
            (MODULE.matches(text) && '.' in text)
    }

    private fun indentation(line: String): Int = line.indexOfFirst { it != ' ' && it != '\t' }.coerceAtLeast(0)
}
