package com.nurvpn.app.config

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * NV-MTU-AUTO qulfi: MASQUE avtomatik MTU (1280..1420) outbound'ga, TUN esa
 * outbound'dan katta bo'lmagan (<=1400) qiymat oladi.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MasqueAutoMtuTest {

    private val keyB =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEIaU7MToJm9NKp8YfGxR6r+/h4mcG7SxI" +
        "8tsW8OR1A5tv/zCzVbCRRh2t87/kxnP6lAy0lkr7qYwu+ox+k3dr6w=="

    private val privKey =
        "MHcCAQEEIA5BbtEj6iVSyB9a3IcrwtKCsSPvL5zLovQUR7QfyrntoAoGCCqGSM49" +
        "AwEHoUQDQgAEHj6Iq8fpkjKfI3EQXnIFebRXCvgiUGX8RG6SZuljZ13QR9unzjBkiY" +
        "/kQebt5BO7ZLsFMeQ5YLWgMzpctEizNQ=="

    private fun conf(mtu: String) = """
        PrivateKey = $privKey
        PublicKey = $keyB
        Address = 172.16.0.2, 2606:4700:110:88a9:f217:e658:f564:1e6a
        MTU = $mtu
        Server = 162.159.198.2
        Port = 443
        SNI = 4pda.to
        Network = h2
        Profile = cloudflare
    """.trimIndent()

    private fun tunMtu(cfg: JSONObject): Int =
        cfg.getJSONArray("inbounds").getJSONObject(0).getInt("mtu")

    private fun outMtu(cfg: JSONObject): Int =
        cfg.getJSONArray("outbounds").getJSONObject(0).getInt("mtu")

    @Test
    fun `standart rejimda TUN 1400 va outbound config MTU sidan past emas`() {
        for ((inMtu, outExpect) in listOf("1280" to 1400, "1360" to 1400, "1400" to 1400, "1420" to 1420)) {
            val cfg = SingBoxConfig.buildMasqueConfig(conf(inMtu))
            assertEquals("config=$inMtu TUN", 1400, tunMtu(cfg))
            assertEquals("config=$inMtu outbound", outExpect, outMtu(cfg))
        }
    }

    @Test
    fun `avtomatik MTU outbound va TUN ni mos qiladi`() {
        for ((override, tunExpect) in listOf(1420 to 1400, 1400 to 1400, 1360 to 1360, 1280 to 1280)) {
            val cfg = SingBoxConfig.buildMasqueConfig(conf("1360"), mtuOverride = override)
            assertEquals("TUN mtu=$override", tunExpect, tunMtu(cfg))
            assertEquals("outbound mtu=$override", override, outMtu(cfg))
        }
    }

    @Test
    fun `avtomatik MTU 1280 dan 1420 gacha cheklanadi`() {
        val low = SingBoxConfig.buildMasqueConfig(conf("1360"), mtuOverride = 900)
        assertEquals(1280, tunMtu(low))
        assertEquals(1280, outMtu(low))
        val high = SingBoxConfig.buildMasqueConfig(conf("1360"), mtuOverride = 9000)
        assertEquals(1400, tunMtu(high))
        assertEquals(1420, outMtu(high))
    }

    @Test
    fun `buildAwgConfig MASQUE uchun MTU override ni uzatadi`() {
        val cfg = SingBoxConfig.buildAwgConfig(conf("1360"), "1.1.1.1", false, 1420)
        assertEquals("masque", cfg.getJSONArray("outbounds").getJSONObject(0).getString("type"))
        assertEquals(1400, tunMtu(cfg))
        assertEquals(1420, outMtu(cfg))
    }

    @Test
    fun `ipv6 bloklanganda IPv6 chiqmaydi va fallback ishlaydi`() {
        val cfg = SingBoxConfig.buildMasqueConfig(conf("1360"), ipv6Blocked = true)
        val proxy = cfg.getJSONArray("outbounds").getJSONObject(0)
        assertTrue("ipv6 maydoni bo'lmasligi kerak", !proxy.has("ipv6"))
        val addrs = cfg.getJSONArray("inbounds").getJSONObject(0).getJSONArray("address")
        for (i in 0 until addrs.length()) {
            assertTrue("TUN'da IPv6 bo'lmasligi kerak: ${addrs.getString(i)}",
                !addrs.getString(i).contains(":"))
        }
        assertEquals(1400, tunMtu(cfg))
        assertEquals(1400, outMtu(cfg))
    }

    @Test
    fun `MTU qadamlari 1280 va 1420 oralig'ida va aylanadi`() {
        val steps = SingBoxConfig.MASQUE_MTU_STEPS
        assertTrue(steps.isNotEmpty())
        assertTrue(steps.all { it in 1280..1420 })
        assertEquals(0, SingBoxConfig.nextMasqueMtuStep(-1))
        assertEquals(1, SingBoxConfig.nextMasqueMtuStep(0))
        assertEquals(0, SingBoxConfig.nextMasqueMtuStep(steps.size - 1))
        assertEquals(0, SingBoxConfig.nextMasqueMtuStep(99))
    }
}
