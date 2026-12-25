/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.amnezia.awg.pages.PageParser

/**
 * Reads the `links` and `about` blocks of `GET /app/config` into [AppInfo], with the rules the
 * Core's `Normalize` (`internal/appinfo/validate.go`) applies when an admin saves them. The two
 * must accept the same values: a value the Core saved and the app refused would be hidden without
 * any sign of why.
 *
 * - **Trim:** surrounding Unicode white space is removed as Go's `strings.TrimSpace` does
 *   ([trimSpace]; Kotlin's `trim()` differs for U+0085 and U+001C to U+001F).
 * - **Link:** null or empty means unset. Otherwise [LinkRule]: an `https://` URL in printable ASCII
 *   without a backslash, with a host (domain name, IPv4, or IPv6 in brackets), a valid port if any,
 *   no user name or password, and well-formed percent escapes, at most [MAX_URL_BYTES] bytes.
 * - **Tagline (`en`, `bn`) and company:** null or empty means unset. Otherwise the trimmed value
 *   must be valid UTF-16 (no lone surrogate, so it encodes to valid UTF-8), a single line, and
 *   without Unicode control or format characters, except zero-width non-joiner and joiner
 *   (U+200C, U+200D), which Bengali needs. At most [MAX_TAGLINE_CODE_POINTS] code points for a
 *   tagline and [MAX_COMPANY_CODE_POINTS] for the company. (Go and the phone may know different
 *   Unicode versions; only a character assigned in one version and not the other can be judged
 *   differently.)
 *
 * A value that breaks a rule becomes null (it is refused, never truncated) and the other fields
 * are kept. Plain Kotlin, JVM-tested.
 *
 * The `login` and `home` blocks have their own parser ([LoginInfoParser]), and so has `pages`
 * ([PageParser]).
 *
 * Block shapes: `links` is an object with the [AppLink.key]s; `about` is
 * `{"tagline": {"en", "bn"}, "company"}`. A block that is missing, JSON null or not an object
 * counts as not sent (see [isBlock]); a key missing inside a block, or a value that is not a
 * string, counts as unset.
 */
object AppInfoParser {
    const val MAX_URL_BYTES = 2048
    const val MAX_TAGLINE_CODE_POINTS = 160
    const val MAX_COMPANY_CODE_POINTS = 100

    private const val ZERO_WIDTH_NON_JOINER = 0x200C
    private const val ZERO_WIDTH_JOINER = 0x200D

    /** True if [block] is a block the Core sent (a JSON object). */
    fun isBlock(block: JsonElement?): Boolean = block is JsonObject

    /** [AppInfo] from the blocks; a block that was not sent leaves its fields null. */
    fun parse(
        links: JsonElement?,
        about: JsonElement?,
        login: JsonElement? = null,
        home: JsonElement? = null,
        pages: JsonElement? = null,
    ): AppInfo = merge(AppInfo.EMPTY, links, about, login, home, pages)

    /**
     * [stored] with each block that was sent replacing its fields (a field null or invalid in the
     * response becomes null); a block that was not sent (older Core) keeps the stored fields.
     */
    fun merge(
        stored: AppInfo,
        links: JsonElement?,
        about: JsonElement?,
        login: JsonElement? = null,
        home: JsonElement? = null,
        pages: JsonElement? = null,
    ): AppInfo {
        var result = stored
        if (links is JsonObject) {
            result = result.copy(
                renewUrl = link(links.string(AppLink.RENEW.key)),
                supportUrl = link(links.string(AppLink.SUPPORT.key)),
                faqUrl = link(links.string(AppLink.FAQ.key)),
                privacyUrl = link(links.string(AppLink.PRIVACY.key)),
                termsUrl = link(links.string(AppLink.TERMS.key)),
                websiteUrl = link(links.string(AppLink.WEBSITE.key)),
            )
        }
        if (about is JsonObject) {
            val tagline = about[KEY_TAGLINE] as? JsonObject
            result = result.copy(
                taglineEn = tagline(tagline?.string(KEY_EN)),
                taglineBn = tagline(tagline?.string(KEY_BN)),
                company = company(about.string(KEY_COMPANY)),
            )
        }
        if (login is JsonObject) result = result.copy(login = LoginInfoParser.parse(login))
        if (home is JsonObject) result = result.copy(homeBanner = LoginInfoParser.parseHome(home))
        if (pages is JsonObject) result = result.copy(pages = PageParser.versions(pages))
        return result
    }

    /** [info] with every field checked again (values read back from storage). */
    fun validated(info: AppInfo): AppInfo = AppInfo(
        renewUrl = link(info.renewUrl),
        supportUrl = link(info.supportUrl),
        faqUrl = link(info.faqUrl),
        privacyUrl = link(info.privacyUrl),
        termsUrl = link(info.termsUrl),
        websiteUrl = link(info.websiteUrl),
        taglineEn = tagline(info.taglineEn),
        taglineBn = tagline(info.taglineBn),
        company = company(info.company),
        login = LoginInfoParser.parse(LoginInfoParser.json(info.login)),
        homeBanner = LoginInfoParser.parseHome(LoginInfoParser.homeJson(info.homeBanner)),
        pages = info.pages.filterValues { it > 0 },
    )

    /** The `links` block for [info], in the wire shape (all six keys, null when unset). */
    fun linksJson(info: AppInfo): JsonObject = buildJsonObject {
        AppLink.entries.forEach { put(it.key, info.url(it)) }
    }

    /** The `about` block for [info], in the wire shape. */
    fun aboutJson(info: AppInfo): JsonObject = buildJsonObject {
        put(KEY_TAGLINE, buildJsonObject {
            put(KEY_EN, info.taglineEn)
            put(KEY_BN, info.taglineBn)
        })
        put(KEY_COMPANY, info.company)
    }

    /** The trimmed link if it follows the link rule ([LinkRule]), else null. */
    fun link(raw: String?): String? {
        val value = raw?.let(::trimSpace)?.takeIf { it.isNotEmpty() } ?: return null
        return value.takeIf(LinkRule::accepts)
    }

    /** The trimmed tagline (English or Bengali) if it follows the text rule, else null. */
    fun tagline(raw: String?): String? = text(raw, MAX_TAGLINE_CODE_POINTS)

    /** The trimmed company name if it follows the text rule, else null. */
    fun company(raw: String?): String? = text(raw, MAX_COMPANY_CODE_POINTS)

    /** The trimmed one-line text if it follows the text rule, else null. */
    internal fun text(raw: String?, maxCodePoints: Int): String? {
        val value = raw?.let(::trimSpace)?.takeIf { it.isNotEmpty() } ?: return null
        return value.takeIf { isLine(it) && it.codePointCount(0, it.length) <= maxCodePoints }
    }

    /** True if [value] is one line without control or format characters (also when it is empty). */
    internal fun isLine(value: String): Boolean {
        if (!isWellFormed(value)) return false
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (!isAllowed(codePoint)) return false
            index += Character.charCount(codePoint)
        }
        return true
    }

    /**
     * [value] without surrounding Unicode white space, as Go's `strings.TrimSpace` (the Unicode
     * White_Space property). Kotlin's `trim()` would also strip U+001C to U+001F, which the Core
     * keeps (and then refuses as control characters), and would keep U+0085, which the Core strips.
     */
    internal fun trimSpace(value: String): String = value.trim(::isUnicodeSpace)

    private fun isUnicodeSpace(c: Char): Boolean = when (c) {
        '\t', '\n', '\u000B', '\u000C', '\r', ' ', '\u0085', '\u00A0', '\u1680',
        in '\u2000'..'\u200A', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000' -> true
        else -> false
    }

    /** False if [value] has a lone surrogate (it would not encode to valid UTF-8). */
    private fun isWellFormed(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                Character.isHighSurrogate(char) -> {
                    if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) return false
                    index += 2
                }
                Character.isLowSurrogate(char) -> return false
                else -> index++
            }
        }
        return true
    }

    /** No line breaks, no control (Cc) or format (Cf) characters except ZWNJ and ZWJ. */
    private fun isAllowed(codePoint: Int): Boolean {
        if (codePoint == ZERO_WIDTH_NON_JOINER || codePoint == ZERO_WIDTH_JOINER) return true
        return when (Character.getType(codePoint).toByte()) {
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false
            else -> true
        }
    }

    /** The string value of [key], or null when it is missing, JSON null or not a string. */
    private fun JsonObject.string(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    private const val KEY_TAGLINE = "tagline"
    private const val KEY_EN = "en"
    private const val KEY_BN = "bn"
    private const val KEY_COMPANY = "company"
}
