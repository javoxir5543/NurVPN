package com.nurvpn.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NV-AI-REAL: real yuklama testi natijalarini baholash va AI oqimining qulfi.
 * Native libbox JVM testda yuklanmaydi, shuning uchun sof mantiq + manba tekshiriladi.
 */
class RealLoadTesterTest {

    @Test
    fun `probe success faqat error bosh va delay manfiy bolmaganda`() {
        assertTrue(RealLoadTester.isProbeSuccess("", 0))
        assertTrue(RealLoadTester.isProbeSuccess(null, 123))
        assertFalse(RealLoadTester.isProbeSuccess("timeout", 0))
        assertFalse(RealLoadTester.isProbeSuccess("", -1))
    }

    @Test
    fun `config faqat IKKALA bosqichdan otsa loyiq`() {
        assertTrue(RealLoadTester.isConfigEligible(120, 340))
        assertTrue(RealLoadTester.isConfigEligible(0, 0))
        assertFalse("1-bosqich o'tmasa rad etilsin", RealLoadTester.isConfigEligible(-1, 340))
        assertFalse("2-bosqich o'tmasa rad etilsin", RealLoadTester.isConfigEligible(120, -1))
        assertFalse(RealLoadTester.isConfigEligible(-1, -1))
    }

    @Test
    fun `pickBest eng kichik ishlaydigan kechikishni tanlaydi`() {
        assertEquals(2, RealLoadTester.pickBest(intArrayOf(-1, 250, 0, 120)))
        assertEquals(1, RealLoadTester.pickBest(intArrayOf(-1, 80)))
        assertEquals(-1, RealLoadTester.pickBest(intArrayOf(-1, -1)))
        assertEquals(-1, RealLoadTester.pickBest(null))
    }

    @Test
    fun `progress foiz 0 dan 100 gacha chegaralanadi`() {
        assertEquals(0, RealLoadTester.progressPercent(0, 10))
        assertEquals(50, RealLoadTester.progressPercent(5, 10))
        assertEquals(100, RealLoadTester.progressPercent(10, 10))
        assertEquals(100, RealLoadTester.progressPercent(15, 10))
        assertEquals(0, RealLoadTester.progressPercent(3, 0))
    }

    @Test
    fun `AI oqimi real testdan keyin avtomatik ulaydi, ping zaxirasi va 16 cheklovi yoq`() {
        val home = src("app/src/main/java/com/nurvpn/app/ui/home/HomeFragment.kt")
        val fn = home.substringAfter("private fun runAiForAwgType(kind: String)")
            .substringBefore("private fun runAIAnalysis()")
        assertFalse("ping zaxirasi qaytmasin", fn.contains("PingTester"))
        assertFalse("16 ta cheklovi qaytmasin", fn.contains("list.size <= 16"))
        assertTrue("real test chaqirilishi kerak", fn.contains("RealLoadTester.measure"))
        assertTrue("eng tezkori avtomatik ulanishi kerak", fn.contains("selectAWG(best, autoConnect = true)"))
        assertTrue("foizli progress yangilanishi kerak", fn.contains("showAiProgress(kind, done, total)"))
        assertTrue("progress bitta umumiy joyda bo'lsin",
            home.contains("aiProgress = fv(R.id.ai_test_progress)"))
        val layout = src("app/src/main/res/layout/item_home_header.xml")
        assertTrue("progress view layoutda bo'lsin", layout.contains("android:id=\"@+id/ai_test_progress\""))
    }

    @Test
    fun `real test ikki bosqichli va ikkalasi talab qilinadi`() {
        val t = src("app/src/main/java/com/nurvpn/app/util/RealLoadTester.kt")
        assertTrue("DNSsiz tunnel bosqichi bo'lsin", t.contains("STAGE_TUNNEL_URLS"))
        assertTrue("haqiqiy domenli bosqich bo'lsin", t.contains("STAGE_REAL_URLS"))
        assertTrue("har ikki bosqich tekshirilsin", t.contains("probeStage(client, STAGE_REAL_URLS"))
        assertTrue("ikkalasi shart", t.contains("isConfigEligible(tunnelDelay, realDelay)"))
    }

    private fun src(rel: String): String {
        for (f in listOf(java.io.File(rel), java.io.File("../$rel"))) {
            if (f.exists()) return f.readText()
        }
        error("Fayl topilmadi: $rel")
    }

    @Test
    fun `AI test tez va ishlamagan config qizil belgilanadi`() {
        val t = src("app/src/main/java/com/nurvpn/app/util/RealLoadTester.kt")
        assertTrue("probe timeout 6s bo'lsin", t.contains("PROBE_TIMEOUT_MS = 6000"))
        assertTrue("config byudjeti 13s bo'lsin", t.contains("CONFIG_BUDGET_MS = 13000"))
        assertFalse("sekin 1.0.0.1 zaxira probi qaytmasin",
            t.contains("http://1.0.0.1/"))
        val home = src("app/src/main/java/com/nurvpn/app/ui/home/HomeFragment.kt")
        assertTrue("ishlamagan config qizil belgi (9999) olishi kerak",
            home.contains("else 9999"))
        assertTrue("natija saqlanishi kerak", home.contains("AWGStore.save(a, a.awgConfigs)"))
    }

    @Test
    fun `AI selector va tez ulash faqat real testdan otgan configni ulaydi`() {
        val t = src("app/src/main/java/com/nurvpn/app/util/RealLoadTester.kt")
        assertTrue("buildConfig hook bo'lsin", t.contains("buildConfig: ((String) -> org.json.JSONObject)? = null"))
        val home = src("app/src/main/java/com/nurvpn/app/ui/home/HomeFragment.kt")
        assertTrue("Xray linklar uchun buildFullConfig ulansin",
            home.contains("SingBoxConfig.buildFullConfig(link, dns, \"\", v6, a)"))
        assertTrue("tez ulash real testdan o'tsin",
            home.contains("candidates.mapNotNull { it.link }, \"fast\""))
        assertTrue("AI selector real testdan o'tsin",
            home.contains("top.mapNotNull { it.link }, \"server\""))
        assertTrue("ishlamagan config qizil (9999) bo'lsin",
            home.contains("top[i].ping = if (delays[i] >= 0) delays[i] else 9999"))
        assertTrue("foiz hisoblanadi", home.contains("qualityPct(delays[i], bestDelay)"))
        assertTrue("umumiy vaqt byudjeti bo'lsin", t.contains("totalBudgetMs"))
        assertTrue("birinchi muvaffaqiyatda to'xtash bo'lsin", t.contains("stopAfterSuccess"))
        assertTrue("AI Selector barcha serverlarni tekshirsin",
            home.contains("val top = ranked.mapNotNull"))
        assertTrue("Tez ulash barcha serverlarni tekshirsin",
            home.contains("com.nurvpn.app.ai.SmartScoreEngine.computeScore"))
    }

    @Test
    fun `AI progress matnlari 3 tilda va bekor qilish faqat VPN ulanganda`() {
        val home = src("app/src/main/java/com/nurvpn/app/ui/home/HomeFragment.kt")
        assertTrue("progress yorlig'i resursdan olinsin", home.contains("R.string.nv_ai_label_fast"))
        assertTrue("AI test faqat VPN ulanganda bekor qilinsin",
            home.contains("cancelled = { TunnelState.isConnected }"))
        for (f in listOf("values", "values-en", "values-ru", "values-uz")) {
            val s = src("app/src/main/res/$f/strings.xml")
            assertTrue("$f: nv_ai_label_fast", s.contains("name=\"nv_ai_label_fast\""))
            assertTrue("$f: nv_ai_label_awg", s.contains("name=\"nv_ai_label_awg\""))
            assertTrue("$f: nv_ai_log_fast", s.contains("name=\"nv_ai_log_fast\""))
        }
    }
}
