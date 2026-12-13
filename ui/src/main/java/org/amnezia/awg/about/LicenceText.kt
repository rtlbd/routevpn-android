/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

/** Splits the bundled licences file (`res/raw/third_party_licences.txt`) for display. JVM-tested. */
object LicenceText {
    /**
     * The paragraphs of [text] (separated by one or more blank lines), in order. Each keeps its
     * own line breaks and indentation; trailing spaces are removed.
     */
    fun paragraphs(text: String): List<String> {
        val paragraphs = mutableListOf<String>()
        val current = mutableListOf<String>()
        for (line in text.lines()) {
            val trimmed = line.trimEnd()
            if (trimmed.isEmpty()) {
                if (current.isNotEmpty()) paragraphs += current.joinToString("\n")
                current.clear()
            } else {
                current += trimmed
            }
        }
        if (current.isNotEmpty()) paragraphs += current.joinToString("\n")
        return paragraphs
    }
}
