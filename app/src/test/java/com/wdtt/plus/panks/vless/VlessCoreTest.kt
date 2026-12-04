package com.wdtt.plus.panks.vless

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VlessCoreTest {
    private val tlsLink = "vless://0a1b2c3d-0000-4000-8000-000000000001@pl.example.com:443" +
        "?type=tcp&security=tls&fp=chrome&alpn=http%2F1.1&sni=pl.example.com&flow=xtls-rprx-vision#%F0%9F%87%B5%F0%9F%87%B1Poland-ivan"
    private val realityLink = "vless://0a1b2c3d-0000-4000-8000-000000000001@203.0.113.5:8443" +
        "?type=tcp&security=reality&pbk=PUBKEY_abc-_&fp=firefox&sni=www.microsoft.com&sid=6ba8&spx=%2F#Finland"

    @Test
    fun parsesTlsLink() {
        val n = VlessCore.parseLink(tlsLink)!!
        assertEquals("pl.example.com", n.host)
        assertEquals(443, n.port)
        assertEquals("tls", n.security)
        assertEquals("http/1.1", n.params["alpn"])
        assertEquals("xtls-rprx-vision", n.params["flow"])
        assertEquals("🇵🇱Poland-ivan", n.remark)
    }

    @Test
    fun rejectsOtherSchemesAndBrokenLinks() {
        assertNull(VlessCore.parseLink("trojan://x@h:443"))
        assertNull(VlessCore.parseLink("vless://nohost"))
        assertNull(VlessCore.parseLink("vless://id@host:99999"))
    }

    @Test
    fun parsesIpv6Host() {
        val n = VlessCore.parseLink("vless://id@[2001:db8::1]:443?security=none#v6")!!
        assertEquals("2001:db8::1", n.host)
        assertEquals(443, n.port)
    }

    @Test
    fun parsesBase64SubscriptionAndDeduplicates() {
        val body = Base64.getEncoder().encodeToString("$tlsLink\n$realityLink\n$tlsLink\n".toByteArray())
        val nodes = VlessCore.parseSubscription(body)
        assertEquals(2, nodes.size)
        val plain = VlessCore.parseSubscription("$tlsLink\nvmess://xxx\n")
        assertEquals(1, plain.size)
    }

    @Test
    fun parsesUserInfoHeader() {
        val info = VlessCore.parseUserInfo("upload=10; download=20; total=100; expire=1767225600", "base64:" +
            Base64.getEncoder().encodeToString("Panks".toByteArray()))
        assertEquals(1767225600L, info.expire)
        assertEquals(100L, info.total)
        assertEquals("Panks", info.title)
    }

    @Test
    fun mirrorsUseOtherDomainsWithSamePath() {
        val nodes = listOf(
            VlessCore.parseLink(tlsLink)!!,
            VlessCore.parseLink(tlsLink.replace("pl.example.com:443", "fi.example.com:443"))!!,
            VlessCore.parseLink(realityLink)!!,
        )
        assertEquals(
            listOf("https://fi.example.com:2096/sub/abc123"),
            VlessCore.mirrorUrls("https://pl.example.com:2096/sub/abc123", nodes),
        )
    }

    @Test
    fun autoConfigUsesBalancerAndObservatory() {
        val nodes = VlessCore.parseSubscription("$tlsLink\n$realityLink")
        val cfg = JSONObject(VlessCore.buildConfig(nodes, null, mapOf("pl.example.com" to "198.51.100.7")))
        val outbounds = cfg.getJSONArray("outbounds")
        val first = outbounds.getJSONObject(0)
        assertEquals("proxy-0", first.getString("tag"))
        val server = first.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
        assertEquals("198.51.100.7", server.getString("address"))
        val tls = first.getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertEquals("pl.example.com", tls.getString("serverName"))
        assertEquals("xtls-rprx-vision", server.getJSONArray("users").getJSONObject(0).getString("flow"))
        val reality = outbounds.getJSONObject(1).getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals("PUBKEY_abc-_", reality.getString("publicKey"))
        assertNotNull(cfg.optJSONObject("observatory"))
        assertEquals("leastPing", cfg.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
            .getJSONObject("strategy").getString("type"))
        assertEquals("tun", cfg.getJSONArray("inbounds").getJSONObject(0).getString("protocol"))
    }

    @Test
    fun selectedServerHasNoBalancer() {
        val nodes = VlessCore.parseSubscription("$tlsLink\n$realityLink")
        val cfg = JSONObject(VlessCore.buildConfig(nodes, nodes[1].key))
        assertFalse(cfg.has("observatory"))
        val rules = cfg.getJSONObject("routing").getJSONArray("rules")
        assertEquals("proxy-0", rules.getJSONObject(rules.length() - 1).getString("outboundTag"))
        assertEquals("203.0.113.5", cfg.getJSONArray("outbounds").getJSONObject(0).getJSONObject("settings")
            .getJSONArray("vnext").getJSONObject(0).getString("address"))
    }

    @Test
    fun rebuildRoundTrips() {
        val n = VlessCore.parseLink(tlsLink)!!
        val again = VlessCore.parseLink(VlessSubscription.rebuild(n))!!
        assertEquals(n, again)
        assertTrue(VlessSubscription.rebuild(n).startsWith("vless://"))
    }
}
