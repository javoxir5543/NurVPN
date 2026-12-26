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
    fun `pickBest eng kichik ishlaydigan kechikishni tanlaydi`() {
        assertEquals(2, RealLoadTester.pickBest(intArrayOf(-1, 250, 0, 120)))
        assertEquals(1, RealLoadTester.pickBest(intArrayOf(-1, 80)))
        assertEquals(-1, RealLoadTester.pickBest(intArrayOf(-1, -1)))
        assertEquals(-1, RealLoadTester.pickBest(null))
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
    }

    private fun src(rel: String): String {
        for (f in listOf(java.io.File(rel), java.io.File("../$rel"))) {
            if (f.exists()) return f.readText()
        }
        error("Fayl topilmadi: $rel")
    }
}
