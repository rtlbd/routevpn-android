/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale

/**
 * Reads the `login` block of `GET /app/config` into [LoginInfo] and the `home` block (the VPN
 * screen) into its banner, with the rules the Core applies when an admin saves them
 * (`internal/appinfo/login.go`); texts and links follow [AppInfoParser].
 *
 * What cannot be shown as meant is left out rather than guessed: a text or link that breaks a rule
 * is dropped, a notice without a text or a banner without a title is dropped as a whole, and so is
 * one whose `ends_at` cannot be read (it might never end). A `style` this build does not know is
 * shown as [AppBanner.Style.NEWS] and an `icon` as none, so that the Core can add more.
 * Plain Kotlin, JVM-tested.
 */
object LoginInfoParser {
    const val MAX_NOTICE_CODE_POINTS = 60
    const val MAX_TITLE_CODE_POINTS = 30
    const val MAX_TEXT_CODE_POINTS = 60

    fun parse(login: JsonElement?): LoginInfo {
        if (login !is JsonObject) return LoginInfo.EMPTY
        return LoginInfo(
            notice = (login["notice"] as? JsonObject)?.let(::notice),
            banner = (login["banner"] as? JsonObject)?.let(::banner),
        )
    }

    /** The banner of the `home` block, null for none. */
    fun parseHome(home: JsonElement?): AppBanner? = ((home as? JsonObject)?.get("banner") as? JsonObject)?.let(::banner)

    /** The `home` block for [banner] in the wire shape. */
    fun homeJson(banner: AppBanner?): JsonObject = buildJsonObject {
        put("banner", banner?.let(::bannerJson) ?: JsonNull)
    }

    /** The `login` block for [info] in the wire shape. */
    fun json(info: LoginInfo): JsonObject = buildJsonObject {
        put("notice", info.notice?.let { notice ->
            buildJsonObject {
                put("text", json(notice.text))
                put("url", notice.url)
                put("ends_at", notice.endsAt?.let(::time))
            }
        } ?: JsonNull)
        put("banner", info.banner?.let(::bannerJson) ?: JsonNull)
    }

    /** Also what [AppBanner.identity] hashes: a changed key or order shows closed banners again. */
    internal fun bannerJson(banner: AppBanner): JsonObject = buildJsonObject {
        put("style", banner.style.key)
        put("icon", banner.icon?.key)
        put("country_code", banner.countryCode)
        put("title", json(banner.title))
        put("text", json(banner.text ?: LocalText(null, null)))
        put("url", banner.url)
        put("ends_at", banner.endsAt?.let(::time))
    }

    private fun notice(block: JsonObject): LoginNotice? {
        val text = text(block["text"], MAX_NOTICE_CODE_POINTS) ?: return null
        val end = end(block["ends_at"]) ?: return null
        return LoginNotice(text, AppInfoParser.link(block.string("url")), end.epochSecond)
    }

    private fun banner(block: JsonObject): AppBanner? {
        val title = text(block["title"], MAX_TITLE_CODE_POINTS) ?: return null
        val end = end(block["ends_at"]) ?: return null
        val country = block.string("country_code")?.takeIf { code -> code.length == 2 && code.all { it in 'A'..'Z' || it in 'a'..'z' } }
        val icon = AppBanner.Icon.entries.firstOrNull { it.key == block.string("icon") }
            ?.takeIf { it != AppBanner.Icon.FLAG || country != null }
        return AppBanner(
            style = AppBanner.Style.entries.firstOrNull { it.key == block.string("style") } ?: AppBanner.Style.NEWS,
            icon = icon,
            countryCode = country?.uppercase(Locale.ROOT)?.takeIf { icon == AppBanner.Icon.FLAG },
            title = title,
            text = text(block["text"], MAX_TEXT_CODE_POINTS),
            url = AppInfoParser.link(block.string("url")),
            endsAt = end.epochSecond,
        )
    }

    private fun text(value: JsonElement?, maxCodePoints: Int): LocalText? {
        val block = value as? JsonObject ?: return null
        val en = AppInfoParser.text(block.string("en"), maxCodePoints)
        val bn = AppInfoParser.text(block.string("bn"), maxCodePoints)
        return if (en == null && bn == null) null else LocalText(en, bn)
    }

    /** A readable end; [epochSecond] null means there is none. */
    private class End(val epochSecond: Long?)

    /** Null when there is a value that is not an RFC 3339 time. */
    private fun end(value: JsonElement?): End? {
        if (value == null || value is JsonNull) return End(null)
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return try {
            End(OffsetDateTime.parse(text).toEpochSecond())
        } catch (e: DateTimeException) {
            null
        }
    }

    private fun time(epochSecond: Long): String = Instant.ofEpochSecond(epochSecond).toString()

    private fun json(text: LocalText) = buildJsonObject {
        put("en", text.en)
        put("bn", text.bn)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
