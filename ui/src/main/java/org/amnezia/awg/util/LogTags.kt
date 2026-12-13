/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.util

/**
 * How the log viewer shows the app's log tags. Code keeps its `"AmneziaWG/<Class>"` tags (and the
 * Go engine logs under `"AmneziaWG/<tunnel>"`), but users only see RouteVPN: the viewer shows and
 * exports those tags as `"RouteVPN/…"`. Only the tag of a `logcat -v threadtime` line changes;
 * messages and continuation lines stay as they are. Plain Kotlin, JVM-tested.
 */
object LogTags {
    /** Prefix of the tags in code. */
    const val CODE_PREFIX = "AmneziaWG/"

    /** What users see instead. */
    const val DISPLAY_PREFIX = "RouteVPN/"

    /** Date, time, optional uid, pid, tid and level of a threadtime line, then the tag. */
    private val THREADTIME_TAG = Regex(
        "^(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}(?:\\s+[0-9A-Za-z_]+)?\\s+\\d+\\s+\\d+\\s+[A-Z]\\s+)" + Regex.escape(CODE_PREFIX),
    )

    /** [line] from `logcat -v threadtime`, with an `AmneziaWG/` tag shown as `RouteVPN/`. */
    fun forDisplay(line: String): String {
        if (!line.contains(CODE_PREFIX)) return line
        return THREADTIME_TAG.replaceFirst(line, "$1" + DISPLAY_PREFIX)
    }
}
