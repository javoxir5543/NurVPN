package com.nurvpn.app.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.Inet6Address

class LeakResult {
    var ipv4: String = "—"; var ipv4Ok = false
    var ipv6: String = "—"; var ipv6Ok = false
    var dns: String = "—"; var dnsOk = false
}

object LeakTester {
    @Volatile var lastVpnActive: Boolean = false
    @Volatile var lastIpv6Blocked: Boolean = false

    /** Faqat global unicast IPv6 (2000::/3) — haqiqiy internet manzil. */
    private fun isGlobalUnicastV6(addr: Inet6Address): Boolean {
        if (addr.isLoopbackAddress) return false
        if (addr.isLinkLocalAddress) return false       // fe80::/10
        if (addr.isSiteLocalAddress) return false       // fec0::/10
        if (addr.isMulticastAddress) return false
        val b = addr.address
        if (b.isEmpty()) return false
        val first = b[0].toInt() and 0xFF
        // ULA (fc00::/7) — lokal, internetga chiqmaydi
        if ((first and 0xFE) == 0xFC) return false
        // Global unicast: 2000::/3 (birinchi 3 bit = 001)
        return (first and 0xE0) == 0x20
    }

    // =====================================================================
    // NV-LEAK-01: HAQIQIY holat tekshiruvi.
    // Avvalgi test faqat interfeys nomlariga qarardi va "1.1.1.1" (IP literal) ni "DNS"
    // deb hal qilardi - hech qachon leak topa olmasdi (har doim yashil).
    // Endi Android tizimidagi VPN tarmog'ining MARSHRUTLARI va DNS ro'yxati tekshiriladi.
    // =====================================================================
    fun test(ctx: Context, cb: (LeakResult) -> Unit) {
        val app = ctx.applicationContext
        Thread {
            val r = LeakResult()
            try {
                audit(app, r)
            } catch (t: Throwable) {
                android.util.Log.w("NurVPN-LEAK", "audit xato: ${t.message}")
            }
            Handler(Looper.getMainLooper()).post { cb(r) }
        }.start()
    }

    /** Marshrut: (IPv6 mi, prefiks uzunligi). */
    private fun routeFamilyPrefix(rt: android.net.RouteInfo): Pair<Boolean, Int> {
        return if (android.os.Build.VERSION.SDK_INT >= 29) {
            val d = rt.destination
            Pair(d.address is Inet6Address, d.prefixLength)
        } else {
            val s = rt.toString().substringBefore(' ')
            Pair(s.contains(':'), s.substringAfter('/', "-1").toIntOrNull() ?: -1)
        }
    }

    /** VPN marshrutlari butun IPv4 (yoki IPv6) fazoni qoplaydimi? (bitta /0 yoki ikkita /1) */
    private fun coversAll(routes: List<android.net.RouteInfo>, v6: Boolean): Boolean {
        var halves = 0
        for (rt in routes) {
            val fp = routeFamilyPrefix(rt)
            if (fp.first != v6) continue
            if (fp.second == 0) return true
            if (fp.second == 1) halves++
        }
        return halves >= 2
    }

    private fun firstGlobalV6(lp: android.net.LinkProperties?): String? {
        if (lp == null) return null
        for (la in lp.linkAddresses) {
            val a = la.address
            if (a is Inet6Address && isGlobalUnicastV6(a)) return a.hostAddress
        }
        return null
    }

    private fun firstV4(lp: android.net.LinkProperties?): String? {
        if (lp == null) return null
        for (la in lp.linkAddresses) {
            val a = la.address
            if (a is Inet4Address && !a.isLoopbackAddress) return a.hostAddress
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun audit(ctx: Context, r: LeakResult) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        var vpnLp: android.net.LinkProperties? = null
        var physV4: String? = null
        var physV6: String? = null
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            val lp = cm.getLinkProperties(n) ?: continue
            if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                vpnLp = lp
            } else if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                if (physV4 == null) physV4 = firstV4(lp)
                if (physV6 == null) physV6 = firstGlobalV6(lp)
            }
        }
        val vl = vpnLp

        // --- IPv4: VPN tarmog'i butun IPv4 fazoni olganmi? ---
        if (vl != null) {
            if (coversAll(vl.routes, false)) {
                val t = firstV4(vl)
                r.ipv4 = if (t != null) "tunnel ($t)" else "tunnel"
                r.ipv4Ok = true
            } else {
                r.ipv4 = "no VPN route"
                r.ipv4Ok = false
            }
        } else {
            r.ipv4 = physV4 ?: "\u2014"
            r.ipv4Ok = false
        }

        // --- IPv6: marshrut VPN'da bo'lishi shart; aks holda pastdagi IPv6 oshkor bo'ladi ---
        if (vl != null) {
            if (coversAll(vl.routes, true)) {
                r.ipv6 = if (lastIpv6Blocked) "blocked" else "tunnel"
                r.ipv6Ok = true
            } else if (physV6 != null) {
                r.ipv6 = physV6
                r.ipv6Ok = false
            } else {
                r.ipv6 = "not_found"
                r.ipv6Ok = true
            }
        } else {
            r.ipv6 = physV6 ?: "not_found"
            r.ipv6Ok = physV6 == null
        }

        // --- DNS: VPN tarmog'ining O'Z DNS ro'yxati bormi? ---
        if (vl != null) {
            val servers = ArrayList<String>()
            for (d in vl.dnsServers) {
                val h = d.hostAddress
                if (h != null) servers.add(h)
            }
            r.dns = if (servers.isEmpty()) "system (VPN DNS yo'q)" else servers.joinToString(", ")
            r.dnsOk = servers.isNotEmpty()
        } else {
            r.dns = "\u2014"
            r.dnsOk = false
        }
        android.util.Log.i("NurVPN-LEAK",
            "audit: vpn=${vl != null} v4=${r.ipv4}/${r.ipv4Ok} v6=${r.ipv6}/${r.ipv6Ok} dns=${r.dns}/${r.dnsOk}")
    }

}

object IPv6Blocker {
    private const val KEY = "block_ipv6"
    // NV-UI-11: sukut O'CHIQ (IPv6 ochiq). Sozlamada qo'lda o'zgartirgan foydalanuvchilarda saqlangan qiymat qoladi.
    fun isBlocked(ctx: Context): Boolean =
        ctx.getSharedPreferences("sec", Context.MODE_PRIVATE)
            .getBoolean(KEY, false)
    fun setBlocked(ctx: Context, v: Boolean) =
        ctx.getSharedPreferences("sec", Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, v).apply()
}

object DNSLeakProtection {
    private const val KEY = "dns_leak"
    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("sec", Context.MODE_PRIVATE)
            .getBoolean(KEY, true)
    fun setEnabled(ctx: Context, v: Boolean) =
        ctx.getSharedPreferences("sec", Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, v).apply()
}
