/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import org.amnezia.awg.account.TEST_PUBLIC_KEY
import org.amnezia.awg.account.api.EngineParamDto
import org.amnezia.awg.account.api.NetworkServerDto
import org.amnezia.awg.account.network.NetworkProfileTestData.DEVICE
import org.amnezia.awg.account.network.NetworkProfileTestData.EXPIRES_MILLIS
import org.amnezia.awg.account.network.NetworkProfileTestData.H1_VALUE
import org.amnezia.awg.account.network.NetworkProfileTestData.I1_VALUE
import org.amnezia.awg.account.network.NetworkProfileTestData.dto
import org.amnezia.awg.account.network.NetworkProfileTestData.obfuscationJson
import org.amnezia.awg.account.network.NetworkProfileTestData.profileJson
import org.amnezia.awg.account.network.NetworkProfileTestData.serverJson
import org.amnezia.awg.crypto.KeyPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkProfileParserTest {
    private fun parse(json: String) = NetworkProfileParser.parse(dto(json))

    @Test
    fun aCoreProfileIsRead() {
        val profile = requireNotNull(parse(profileJson()))
        assertEquals(DEVICE, profile.deviceId)
        assertEquals("10.200.0.2/32", profile.address)
        assertNull(profile.addressV6)
        assertEquals(listOf("1.1.1.1", "1.0.0.1"), profile.dns)
        assertEquals(1280, profile.mtu)
        assertEquals(25, profile.persistentKeepalive)
        assertEquals(listOf("0.0.0.0/0", "::/0"), profile.allowedIps)
        assertEquals(EXPIRES_MILLIS, profile.expiresAtMillis)
        assertEquals(2, profile.servers.size)
        assertEquals(listOf("sg"), profile.regions)
        assertEquals(2, profile.serversIn("sg").size)
        val server = profile.servers[0]
        assertEquals("SG", server.countryCode)
        assertEquals("Singapore", server.city)
        assertEquals("sg-1.vpn.example.net:51820", server.endpoint)
        assertEquals("sg-1.vpn.example.net", server.host)
        assertEquals(51820, server.port)
        assertEquals(TEST_PUBLIC_KEY, server.serverPublicKey)
        // Order and values kept exactly as sent.
        assertEquals(listOf("Jc", "Jmin", "Jmax", "S1", "S2", "H1", "H2", "H3", "H4", "I1"), server.obfuscation.map { it.key })
        assertEquals(H1_VALUE, server.obfuscation.first { it.key == "H1" }.value)
        assertEquals(I1_VALUE, server.obfuscation.last().value)
    }

    @Test
    fun unknownFieldsAndAnIpv6AddressAreAccepted() {
        val json = profileJson().replace("\"address_v6\":null", "\"address_v6\":\"fd86:ea04:1115::2/128\",\"later\":1")
        assertEquals("fd86:ea04:1115::2/128", parse(json)?.addressV6)
        assertNull("an invalid IPv6 address is dropped", parse(profileJson().replace("\"address_v6\":null", "\"address_v6\":\"fd86::zz/128\""))?.addressV6)
    }

    @Test
    fun expiresAtAcceptsOffsetsAndFractions() {
        assertEquals(EXPIRES_MILLIS, parse(profileJson(expiresAt = "2027-01-11T06:00:00+06:00"))?.expiresAtMillis)
        assertEquals(EXPIRES_MILLIS + 500, parse(profileJson(expiresAt = "2027-01-11T00:00:00.5Z"))?.expiresAtMillis)
    }

    @Test
    fun aProfileTheTunnelCannotUseIsRefused() {
        assertNull("no device id", parse(profileJson().replace("\"device_id\":\"$DEVICE\",", "")))
        assertNull("bad address", parse(profileJson(address = "10.200.0.256/32")))
        assertNull("no prefix", parse(profileJson(address = "10.200.0.2")))
        assertNull("bad expiry", parse(profileJson(expiresAt = "next month")))
        assertNull("no DNS", parse(profileJson().replace("[\"1.1.1.1\",\"1.0.0.1\"]", "[\"dns.example\"]")))
        assertNull("no routes", parse(profileJson().replace("[\"0.0.0.0/0\",\"::/0\"]", "[]")))
    }

    @Test
    fun smallFaultsAreDroppedNotFatal() {
        val json = profileJson()
            .replace("\"mtu\":1280", "\"mtu\":70000")
            .replace("\"persistent_keepalive\":25", "\"persistent_keepalive\":-1")
            .replace("[\"1.1.1.1\",\"1.0.0.1\"]", "[\"1.1.1.1\",\"evil\\nPostUp = x\"]")
        val profile = requireNotNull(parse(json))
        assertNull(profile.mtu)
        assertEquals(0, profile.persistentKeepalive)
        assertEquals(listOf("1.1.1.1"), profile.dns)
    }

    @Test
    fun badServersAreDroppedAndTheOthersKept() {
        val bad = listOf(
            serverJson(region = "Not A Region"),
            serverJson(region = "auto"),
            serverJson(country = "SGP"),
            serverJson(endpoint = "sg-1.vpn.example.net"),
            serverJson(endpoint = "sg-1.vpn.example.net:0"),
            serverJson(endpoint = "sg-1.vpn.example.net:70000"),
            serverJson(endpoint = "sg 1.example.net:51820"),
            serverJson(endpoint = "fd00::1:51820"),
            serverJson(endpoint = "1.2.3:51820"),
            serverJson(key = "not-a-key"),
            serverJson(key = "AAAA"),
            serverJson(obfuscation = """[{"key":"PostUp","value":"rm -rf /"}]"""),
            serverJson(obfuscation = """[{"key":"Jc","value":"4"},{"key":"Jc","value":"5"}]"""),
            serverJson(obfuscation = """[{"key":"Jc","value":"4\nPrivateKey = x"}]"""),
            serverJson(obfuscation = """[{"key":"Jc","value":"4 # comment"}]"""),
            serverJson(obfuscation = """[{"key":"Jc","value":""}]"""),
            serverJson(obfuscation = """[{"key":"Jc"}]"""),
        )
        val good = listOf(
            serverJson(region = "us-east", country = "us", endpoint = "203.0.113.9:443"),
            serverJson(region = "de", country = "DE", endpoint = "[2001:db8::1]:51820", city = "Frankfurt"),
        )
        val profile = requireNotNull(parse(profileJson(servers = bad + good)))
        assertEquals(listOf("us-east", "de"), profile.servers.map { it.regionCode })
        assertEquals("US", profile.servers[0].countryCode)
        assertEquals("2001:db8::1", profile.servers[1].host)
        assertEquals(51820, profile.servers[1].port)
    }

    @Test
    fun aProfileWithoutServersIsStillAProfile() {
        val profile = requireNotNull(parse(profileJson(servers = emptyList())))
        assertTrue(profile.servers.isEmpty())
        assertNotNull(parse(profileJson().replace(Regex("\"servers\":\\[.*]}$"), "\"servers\":null}")))
    }

    @Test
    fun aBadCityIsShownEmpty() {
        val server = NetworkProfileParser.server(
            NetworkServerDto("sg", "SG", "Sing\u0007apore", "203.0.113.1:51820", TEST_PUBLIC_KEY, emptyList()),
        )
        assertEquals("", server?.city)
    }

    @Test
    fun tooManyParametersDropTheServer() {
        val params = (1..NetworkProfileParser.MAX_PARAMS + 1).map { EngineParamDto("Jc", "$it") }
        assertNull(NetworkProfileParser.server(NetworkServerDto("sg", "SG", "", "203.0.113.1:51820", TEST_PUBLIC_KEY, params)))
        val long = EngineParamDto("I1", "a".repeat(NetworkProfileParser.MAX_PARAM_LENGTH + 1))
        assertNull(NetworkProfileParser.server(NetworkServerDto("sg", "SG", "", "203.0.113.1:51820", TEST_PUBLIC_KEY, listOf(long))))
    }

    @Test
    fun theWireShapeReadsBackTheSame() {
        val profile = requireNotNull(parse(profileJson()))
        assertEquals(profile, NetworkProfileParser.parse(NetworkProfileParser.toDto(profile)))
    }

    @Test
    fun addressChecks() {
        assertTrue(NetworkProfileParser.isIpv6("::"))
        assertTrue(NetworkProfileParser.isIpv6("::ffff:192.0.2.1"))
        assertTrue(NetworkProfileParser.isIpv6("2001:db8:0:0:0:0:0:1"))
        assertFalse(NetworkProfileParser.isIpv6("2001:db8::1::2"))
        assertFalse(NetworkProfileParser.isIpv6("2001:db8:0:0:0:0:0:0:1"))
        assertFalse(NetworkProfileParser.isIpv6(":::1"))
        assertFalse(NetworkProfileParser.isIpv4("01.2.3.4"))
        assertTrue(NetworkProfileParser.isIpv4("192.0.2.255"))
    }

    @Test
    fun toStringNeverShowsSecrets() {
        val json = profileJson()
        val dto = dto(json)
        val profile = requireNotNull(NetworkProfileParser.parse(dto))
        val printed = listOf(
            dto.toString(),
            dto.servers!!.first().toString(),
            dto.servers!!.first().obfuscation!!.first { it.key == "H1" }.toString(),
            profile.toString(),
            profile.servers.first().toString(),
            profile.servers.first().obfuscation.toString(),
            CachedNetworkProfile(profile, NetworkProfileTestData.ETAG, 1, 1).toString(),
        )
        for (text in printed) {
            for (secret in listOf(H1_VALUE, I1_VALUE, TEST_PUBLIC_KEY, "sg-1.vpn.example.net", "203.0.113.2", "10.200.0.2", "1.1.1.1", DEVICE)) {
                assertFalse("$text shows a secret", text.contains(secret))
            }
        }
        assertTrue(obfuscationJson().contains(H1_VALUE))
    }

    private fun ranked(vararg ranks: String?): List<String> = ranks.mapIndexed { i, rank ->
        serverJson(endpoint = "203.0.113.${i + 1}:51820", key = KeyPair().publicKey.toBase64(), rank = rank)
    }

    private fun ranksOf(servers: List<String>) = requireNotNull(parse(profileJson(servers = servers))).servers.map { it.autoRank }

    @Test
    fun theAutoOrderIsRead() {
        assertEquals(listOf(3, 1, 2), ranksOf(ranked("3", "1", "2")))
        assertEquals("an older Core", listOf(null, null), ranksOf(ranked(null, null)))
        assertEquals(listOf(null, null), ranksOf(ranked("null", "null")))
        assertFalse(requireNotNull(parse(profileJson())).hasAutoRanks)
    }

    @Test
    fun anInconsistentAutoOrderIsNoOrderAndDropsNoServer() {
        for (ranks in listOf(listOf("0", "1"), listOf("-1", "2"), listOf("1", "1"), listOf("1", null))) {
            assertEquals("$ranks", listOf(null, null), ranksOf(ranked(*ranks.toTypedArray())))
        }
    }

    @Test
    fun aDroppedServerLeavesAGapInTheAutoOrder() {
        val servers = ranked("2", "1", "3").toMutableList()
        servers[1] = servers[1].replace(":51820", ":0")
        assertEquals(listOf(2, 3), ranksOf(servers))
        // The check sees the dropped server too: the same rank twice is no order.
        assertEquals(listOf(null, null), ranksOf(ranked("2", "2", "3").toMutableList().also { it[1] = it[1].replace(":51820", ":0") }))
    }

    @Test
    fun aRankOfTheWrongTypeMeansNoOrderNotAFailedAnswer() {
        for (rank in listOf("\"1\"", "1.5", "true", "{}", "[1]", "99999999999")) {
            assertEquals(rank, listOf(null, null), ranksOf(ranked(rank, "2")))
        }
    }

    @Test
    fun ranksOfAnEarlierProfileAreMatchedByKey() {
        val servers = ranked("3", "1", "2")
        val earlier = requireNotNull(parse(profileJson(servers = servers)))
        fun plain(json: String) = json.replace(Regex(",\"auto_rank\":\\d+"), "")
        // The first server moved to another address, the second is gone, one is new.
        val new = serverJson(endpoint = "203.0.113.9:51820", key = KeyPair().publicKey.toBase64())
        val answer = requireNotNull(parse(profileJson(servers = listOf(new, plain(servers[0]).replace("203.0.113.1:", "203.0.113.8:"), plain(servers[2])))))
        val kept = answer.withAutoRanksOf(earlier)
        assertEquals("numbered again from 1, the new one without", listOf(null, 2, 1), kept.servers.map { it.autoRank })
        assertEquals(answer.servers, kept.servers.map { it.copy(autoRank = null) })
        // It survives storage, although not every server has a rank.
        assertEquals(kept, NetworkProfileParser.parse(NetworkProfileParser.toDto(kept), stored = true))

        assertEquals("another device's order is not used", answer, answer.withAutoRanksOf(earlier.copy(deviceId = "other")))
        assertEquals("its own order wins", earlier, earlier.withAutoRanksOf(kept))
        assertEquals("nothing in common", null, requireNotNull(parse(profileJson(servers = listOf(new)))).withAutoRanksOf(earlier).servers.single().autoRank)
    }
}
