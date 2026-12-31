/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.serialization.json.Json
import org.amnezia.awg.account.api.ApiHosts
import org.amnezia.awg.account.api.StoredApiHosts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApiHostsTest {
    private var now = 1_000_000_000L
    private var stored = StoredApiHosts()
    private var saves = 0

    private fun hosts(vararg urls: String = arrayOf("https://main.example.com", "https://old.example.com")) = ApiHosts(
        urls.toList(),
        load = { stored },
        save = {
            stored = it.stored()
            saves++
        },
        now = { now },
    )

    private fun ApiHosts.names() = order().map { it.host }
    private fun ApiHosts.url(name: String) = all().first { it.host == name }
    private fun ApiHosts.learnt(json: String) = learn(Json.parseToJsonElement(json))

    @Test
    fun theCoresListComesFirstAndNoBuiltInDomainIsLost() {
        val hosts = hosts()
        hosts.learnt("""{"hosts":["new.example.org","main.example.com"]}""")
        val expected = listOf("new.example.org", "main.example.com", "old.example.com")
        assertEquals(expected, hosts.names())
        assertEquals("after a restart", expected, hosts().names())
        hosts.learnt("""{"hosts":["new.example.org","main.example.com"]}""")
        assertEquals("nothing new, nothing written", 1, saves)
    }

    @Test
    fun aBlockWithoutAUsableNameChangesNothing() {
        val hosts = hosts()
        hosts.learnt("""{"hosts":["new.example.org"]}""")
        hosts.learn(null)
        val bad = listOf(
            "null", "[]", "{}", """{"hosts":null}""", """{"hosts":[]}""",
            """{"hosts":["1.2.3.4","localhost","https://a.example","a.example/x","A.example","a..example","-a.example","a.example:8443","u@a.example",7,null]}""",
        )
        bad.forEach { hosts.learnt(it) }
        assertEquals("new.example.org", hosts.names().first())
        assertEquals(3, hosts.names().size)
    }

    @Test
    fun aBuildWithOneAddressKeepsToIt() {
        stored = StoredApiHosts(names = listOf("new.example.org"))
        val hosts = hosts("https://staging.example.com")
        hosts.learnt("""{"hosts":["main.example.com"]}""")
        assertEquals(listOf("staging.example.com"), hosts.names())
    }

    @Test
    fun theOneThatAnsweredStaysInUseAndTheMainOneGetsAnotherTryAfterAnHour() {
        val hosts = hosts()
        hosts.answered(hosts.url("old.example.com"), listOf(hosts.url("main.example.com")))
        assertEquals(listOf("old.example.com", "main.example.com"), hosts.names())
        assertEquals("after a restart", "old.example.com", hosts().names().first())
        now += ApiHosts.MAIN_RETRY_MILLIS
        assertEquals("main.example.com", hosts.names().first())
        // Still blocked: another hour.
        hosts.answered(hosts.url("old.example.com"), listOf(hosts.url("main.example.com")))
        assertEquals("old.example.com", hosts.names().first())
        now += ApiHosts.MAIN_RETRY_MILLIS
        hosts.answered(hosts.url("main.example.com"), emptyList())
        assertEquals("main.example.com", hosts.names().first())
        assertNull(stored.used)
    }

    @Test
    fun aFailedDomainIsTriedLastForTenMinutes() {
        val hosts = hosts("https://a.example.com", "https://b.example.com", "https://c.example.com")
        hosts.answered(hosts.url("a.example.com"), listOf(hosts.url("b.example.com")))
        assertEquals(listOf("a", "c", "b"), hosts.names().map { it.first().toString() })
        now += ApiHosts.FAILED_MILLIS
        assertEquals(listOf("a", "b", "c"), hosts.names().map { it.first().toString() })
        hosts.answered(hosts.url("a.example.com"), listOf(hosts.url("b.example.com")))
        hosts.networkChanged()
        assertEquals(listOf("a", "b", "c"), hosts.names().map { it.first().toString() })
    }

    @Test
    fun aCallThatRanOutOfTimeIsContinuedByTheNext() {
        val hosts = hosts("https://a.example.com", "https://b.example.com", "https://c.example.com")
        hosts.ranOut(hosts.url("c.example.com"))
        assertEquals("c.example.com", hosts.names().first())
        hosts.answered(hosts.url("a.example.com"), emptyList())
        assertEquals("a.example.com", hosts.names().first())
    }

    @Test
    fun aClockSetBackDoesNotKeepTheMainDomainAway() {
        stored = StoredApiHosts(used = "https://old.example.com/", usedSince = now + 1)
        assertEquals("main.example.com", hosts().names().first())
    }
}
