/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.amnezia.awg.appinfo.AppInfoParser
import org.amnezia.awg.appinfo.LocalText
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime

/**
 * Reads the pages' versions in `GET /app/config` (`pages`) and one page (`GET /app/pages/{page}`),
 * with the limits the Core applies when an admin saves it (`internal/appinfo/pages.go`).
 *
 * A page that breaks a rule is refused as a whole: a privacy policy with a part missing would say
 * something else than what was written. Plain Kotlin, JVM-tested.
 */
object PageParser {
    const val MAX_SECTIONS = 50
    const val MAX_TITLE_CODE_POINTS = 120
    const val MAX_TEXT_CODE_POINTS = 4000

    /** The version of each written page; a page that is null, missing or not a positive number is not written. */
    fun versions(pages: JsonObject): Map<AppPage, Long> = buildMap {
        for (page in AppPage.entries) {
            val version = positive(pages[page.key]) ?: continue
            put(page, version)
        }
    }

    /** The `pages` block for [versions], in the wire shape. */
    fun versionsJson(versions: Map<AppPage, Long>): JsonObject = buildJsonObject {
        AppPage.entries.forEach { put(it.key, versions[it]) }
    }

    /** The page in the `data` of an answer or in the stored copy; null if it cannot be shown as written. */
    fun page(expected: AppPage, data: JsonElement?): PageContent? {
        if (data !is JsonObject || data.string("page") != expected.key) return null
        val version = positive(data["version"]) ?: return null
        val sections = data["sections"] as? JsonArray ?: return null
        if (sections.isEmpty() || sections.size > MAX_SECTIONS) return null
        return PageContent(version, time(data.string("updated_at")), sections.map { section(it) ?: return null })
    }

    /** [content] in the wire shape, read back by [page]. */
    fun json(page: AppPage, content: PageContent): JsonObject = buildJsonObject {
        put("page", page.key)
        put("version", content.version)
        put("updated_at", content.updatedAt?.let { Instant.ofEpochSecond(it).toString() })
        put("sections", JsonArray(content.sections.map { section ->
            buildJsonObject {
                put("title", json(section.title))
                put("text", json(section.text))
            }
        }))
    }

    private fun section(value: JsonElement): PageSection? {
        val block = value as? JsonObject ?: return null
        val title = text(block["title"]) { AppInfoParser.text(it, MAX_TITLE_CODE_POINTS) } ?: return null
        val text = text(block["text"], ::lines) ?: return null
        return PageSection(title, text)
    }

    /** Null when a language breaks the rule or none is set. */
    private fun text(value: JsonElement?, rule: (String) -> String?): LocalText? {
        val block = value as? JsonObject ?: return null
        val en = block.string("en")?.takeIf { it.isNotEmpty() }
        val bn = block.string("bn")?.takeIf { it.isNotEmpty() }
        if (en == null && bn == null) return null
        return LocalText(en?.let { rule(it) ?: return null }, bn?.let { rule(it) ?: return null })
    }

    /** Several lines, each following the one-line rule; blank lines stay. */
    private fun lines(raw: String): String? {
        val value = AppInfoParser.trimSpace(raw.replace("\r\n", "\n")).takeIf { it.isNotEmpty() } ?: return null
        if (value.codePointCount(0, value.length) > MAX_TEXT_CODE_POINTS) return null
        val valid = value.split('\n').all { AppInfoParser.isLine(it) }
        return value.takeIf { valid }
    }

    private fun positive(value: JsonElement?): Long? =
        (value as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it > 0 }

    private fun time(value: String?): Long? = try {
        value?.let { OffsetDateTime.parse(it).toEpochSecond() }
    } catch (e: DateTimeException) {
        null
    }

    private fun json(text: LocalText) = buildJsonObject {
        put("en", text.en)
        put("bn", text.bn)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** The lines of a section's text. Plain Kotlin, JVM-tested. */
object PageText {
    data class Line(val text: String, val bullet: Boolean)

    fun lines(text: String): List<Line> = text.split('\n').map { line ->
        if (line.startsWith(BULLET)) Line(line.substring(BULLET.length).trim(), true) else Line(line.trimEnd(), false)
    }

    private const val BULLET = "- "
}
