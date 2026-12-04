package com.wdtt.plus.panks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanksFleetTest {
    private fun server(id: String, domain: String) =
        PanksServer(id = id, name = id, domain = domain, panelPort = 30000, webBasePath = "abc", apiToken = "t", inboundId = 1)

    @Test
    fun extendKeepsUnlimitedAndCountsFromLaterDate() {
        val now = 1_000_000_000_000L
        assertEquals(0L, PanksFleet.extendedExpiry(0L, now))
        assertEquals(now + PanksFleet.MONTH_MS, PanksFleet.extendedExpiry(now - 5, now))
        assertEquals(now + 10 + PanksFleet.MONTH_MS, PanksFleet.extendedExpiry(now + 10, now))
    }

    @Test
    fun mergeJoinsSameEmailAcrossServers() {
        val a = XuiClient("ivan", "u1", "s1", 100, true, "family", "")
        val b = XuiClient("ivan", "u1", "s1", 200, false, "", "")
        val merged = PanksFleet.mergeUsers(mapOf("A" to listOf(a), "B" to listOf(b)))
        assertEquals(1, merged.size)
        val u = merged.single()
        assertEquals(200L, u.expiryTime)
        assertFalse(u.enable)
        assertEquals("family", u.group)
        assertEquals(setOf("A", "B"), u.serverIds)
    }

    @Test
    fun peersAreAllOtherServers() {
        val servers = listOf(server("A", "a.example.com"), server("B", "b.example.com"), server("C", "c.example.com"))
        assertEquals(
            listOf("https://b.example.com:2096/sub/", "https://c.example.com:2096/sub/"),
            PanksFleet.peersFor(servers[0], servers),
        )
    }

    @Test
    fun apiBaseIncludesBasePath() {
        assertEquals("https://a.example.com:30000/abc/panel/api", server("A", "a.example.com").apiBase)
        assertEquals("https://a.example.com:30000/panel/api", server("A", "a.example.com").copy(webBasePath = "").apiBase)
    }

    @Test
    fun userNamesSplitAndDeduplicate() {
        assertEquals(listOf("ivan", "olga", "petr"), parseUserNames("ivan, olga\npetr;ivan,"))
    }

    @Test
    fun shellQuoteSurvivesQuotes() {
        assertEquals("'it'\\''s'", PanksInstaller.shellQuote("it's"))
    }

    @Test
    fun bootstrapPassesSecretsOnlyInsideScript() {
        val request = InstallRequest(
            host = "1.2.3.4", sshPort = 22, sshUser = "root", sshPassword = "secret",
            domain = "Pl.Example.com", panelPort = 31000, subPort = 2096, remark = "Poland",
            acmeEmail = "", siteHtml = "", users = emptyList(),
        )
        val script = PanksInstaller.bootstrapScript(request, listOf("https://a.example.com:2096/sub/"))
        assertTrue(script.contains("export PANKS_DOMAIN='pl.example.com'"))
        assertTrue(script.contains("export PANKS_NONINTERACTIVE='1'"))
        assertFalse(script.contains("secret"))
    }

    @Test
    fun parseResultReadsLastLine() {
        val out = "log\nPANKS_RESULT {\"ok\":true,\"domain\":\"a.example.com\",\"inboundId\":3}\n"
        assertEquals(3, PanksInstaller.parseResult(out).getInt("inboundId"))
    }

    @Test(expected = IllegalStateException::class)
    fun parseResultFailsOnError() {
        PanksInstaller.parseResult("PANKS_RESULT {\"ok\":false,\"error\":\"домен не указывает на сервер\"}")
    }
}
