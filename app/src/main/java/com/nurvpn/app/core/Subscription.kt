package com.nurvpn.app.core

class Subscription(
    @JvmField var id: String,
    @JvmField var url: String,
    @JvmField var name: String
) {
    @JvmField var lastUpdated: Long = 0
    /** Tartib — pastdan yuqoriga (0 = eng yuqori). */
    @JvmField var order: Int = 0
    /** Saralash rejimi: default, ping_asc, ping_desc, name_asc, name_desc */
    @JvmField var sortMode: String = "default"
    @JvmField var updateIntervalHours: Int = 24
    @JvmField var expireAt: Long = 0
    @JvmField var trafficUsed: Long = 0
    @JvmField var trafficTotal: Long = 0
    @JvmField var serverCount: Int = 0

    // ═══ ★ FIX149-SUBINFO: obuna HTTP header'laridan keladigan metama'lumot
    //
    //   Bular HECH QAYERDA saqlanmasdi — shuning uchun karta qayta
    //   chizilganda (fragment qayta yaratilganda, tab almashganda)
    //   ma'lumot YO'QOLARDI. Endi diskda saqlanadi.

    /** `profile-update-interval` — yangilanish intervali (kun). 0 = noma'lum. */
    @JvmField var updateIntervalDays: Int = 0

    /** `profile-web-page-url` — provayder sayti. */
    @JvmField var webPage: String = ""

    /** `support-url` — qo'llab-quvvatlash havolasi. */
    @JvmField var supportUrl: String = ""

    /** `announce` — provayder e'loni. */
    @JvmField var announce: String = ""

    /** Karta uchun qulay ko'rinish: "domen.com" (sxemasiz). */
    fun webPageShort(): String = shortUrl(webPage)

    /** Karta uchun qulay ko'rinish: support domeni yoki "Support". */
    fun supportShort(): String = shortUrl(supportUrl)

    private fun shortUrl(u: String): String {
        if (u.isBlank()) return ""
        var s = u.trim()
        s = s.removePrefix("https://").removePrefix("http://")
        s = s.removePrefix("t.me/").removePrefix("telegram.me/")
        s = s.trimEnd('/')
        if (s.length > 26) s = s.take(25) + "…"
        return s
    }

    /** Asosiy (Home) ekranda ko'rsatilmasin — faqat Serverlar bo'limida ko'rinadi. */
    @JvmField var hiddenOnHome: Boolean = false

    /** Crypt1 shifrlangan linkdan kelgan — QR/copy bloklanadi. */
    @JvmField var encrypted: Boolean = false

    fun isExpired(now: Long = System.currentTimeMillis()): Boolean =
        expireAt > 0 && now >= expireAt   // NV-SUB-01: SubLimit bilan bir xil

    fun daysLeft(now: Long = System.currentTimeMillis()): Int {
        if (expireAt <= 0) return -1
        // NV-SUB-01: tugagan bo'lsa -1 (kasr kunlar 0 ga yumaloqlanib "1 kun qoldi" deb ko'rsatilmasin)
        if (now >= expireAt) return -1
        return ((expireAt - now) / 86400_000L).toInt()
    }

    fun trafficPercent(): Int {
        if (trafficTotal <= 0) return -1
        return ((trafficUsed * 100) / trafficTotal).toInt()
    }
}

/**
 * NV-SUB-01: obuna limiti (trafik / muddat) uchun YAGONA joy.
 *  - parse():  `subscription-userinfo` ni o'qiydi (kasr / ilmiy yozuv, vergul, sekund yoki ms)
 *  - set():    qiymatlarni yozadi; header yo'q / 0 bo'lsa ESKI limit TOZALANADI (stale qolmasin)
 *  - state():  muddat yoki trafik tugaganmi
 *  - refreshInfo(): obuna HEADER'larini tarmoqdan o'qib yangilaydi (tanasiz, tez)
 */
object SubLimit {
    enum class State { OK, EXPIRED, TRAFFIC }

    class Info(@JvmField val used: Long, @JvmField val total: Long, @JvmField val expireAtMs: Long)

    fun parse(header: String?): Info? {
        if (header.isNullOrBlank()) return null
        var up = 0L
        var down = 0L
        var total = 0L
        var exp = 0L
        var any = false
        for (part in header.split(';', ',')) {
            val i = part.indexOf('=')
            if (i <= 0) continue
            val v = num(part.substring(i + 1))
            when (part.substring(0, i).trim().lowercase()) {
                "upload" -> up = v
                "download" -> down = v
                "total" -> total = v
                "expire" -> exp = v
                else -> continue
            }
            any = true
        }
        if (!any) return null
        val expMs = if (exp <= 0L) 0L else if (exp < 100_000_000_000L) exp * 1000L else exp
        return Info(up + down, total, expMs)
    }

    private fun num(s: String): Long {
        val t = s.trim()
        t.toLongOrNull()?.let { return it }
        val d = t.toDoubleOrNull() ?: return 0L
        return if (d.isNaN() || d < 0.0) 0L else d.toLong()
    }

    fun set(sub: Subscription, used: Long, total: Long, expireAtMs: Long) {
        sub.trafficUsed = used
        sub.trafficTotal = total
        sub.expireAt = expireAtMs
    }

    fun stateOf(used: Long, total: Long, expireAtMs: Long, now: Long = System.currentTimeMillis()): State = when {
        expireAtMs > 0L && now >= expireAtMs -> State.EXPIRED
        total > 0L && used >= total -> State.TRAFFIC
        else -> State.OK
    }

    fun state(sub: Subscription?): State =
        if (sub == null) State.OK else stateOf(sub.trafficUsed, sub.trafficTotal, sub.expireAt)

    /** Server linkiga mos obuna (AWG / qo'lda qo'shilgan serverda obuna yo'q -> null). */
    fun findSub(subs: List<Subscription>, servers: List<ServerItem>, link: String): Subscription? {
        val sid = servers.firstOrNull { it.link == link }?.subId ?: return null
        return subs.firstOrNull { it.id == sid }
    }

    /** Tarmoqdan FAQAT header'larni o'qiydi. true - javob keldi (2xx), qiymatlar yangilandi. Fon oqimida chaqiring. */
    fun refreshInfo(ctx: android.content.Context, sub: Subscription, timeoutMs: Int = 8000): Boolean {
        val url = sub.url
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        var c: java.net.HttpURLConnection? = null
        try {
            c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = true
            val hwid = com.nurvpn.app.util.HwidHelper.fromContext(ctx)
            c.setRequestProperty("User-Agent", "INCY/3.7.0/android")
            c.setRequestProperty("Accept", "*/*")
            c.setRequestProperty("x-hwid", hwid)
            c.setRequestProperty("x-device-id", hwid)
            c.setRequestProperty("x-platform", "android")
            c.setRequestProperty("x-client", "incy")
            c.setRequestProperty("accept-language", "en-US,en;q=0.9")
            c.setRequestProperty("x-device-os", "Android")
            c.setRequestProperty("x-ver-os", android.os.Build.VERSION.RELEASE ?: "13")
            c.setRequestProperty("x-device-model", android.os.Build.MODEL ?: "SM-S918B")
            c.setRequestProperty("x-app-version", "3.6.0")
            c.setRequestProperty("x-sub-request", "1")
            c.setRequestProperty("x-ver", "3.6.0")
            if (c.responseCode !in 200..299) return false
            val h = c.getHeaderField("subscription-userinfo") ?: c.getHeaderField("x-subscription-userinfo")
            val info = parse(h)
            set(sub, info?.used ?: 0L, info?.total ?: 0L, info?.expireAtMs ?: 0L)
            if (state(sub) == State.OK) clearBypassFor(ctx, sub)   // NV-SUB-07
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            try { c?.disconnect() } catch (_: Throwable) { }
        }
    }

    class Refresh(@JvmField val changed: Int, @JvmField val renewed: List<String>)

    /** Limit qaytdi (holat OK) - "Baribir ulanish" belgisi eskirgan bo'lib qolmasin. */
    private fun clearBypassFor(ctx: android.content.Context, sub: Subscription) {
        try {
            val prefs = ctx.getSharedPreferences("main", android.content.Context.MODE_PRIVATE)
            val bl = prefs.getString("limit_bypass_link", null) ?: return
            val servers = com.nurvpn.app.storage.ServerStore.load(ctx)
            if (servers.any { it.link == bl && it.subId == sub.id }) prefs.edit().remove("limit_bypass_link").apply()
        } catch (_: Throwable) { }
    }

    /**
     * NV-SUB-07: obunalarning limit ma'lumotini (header-only) YANGILAYDI. Fon polling'i YO'Q: faqat chaqirilganda,
     * va har obuna uchun cheklangan tezlikda (limiti tugagan - [blockedEveryMs], qolganlari - [okEveryMs]).
     * Tarmoq xatosida vaqt belgilanmaydi (keyingi safar qayta uriniladi). Fon oqimida chaqiring.
     */
    fun refreshStale(ctx: android.content.Context, subs: List<Subscription>,
                     blockedEveryMs: Long = 10 * 60_000L, okEveryMs: Long = 3 * 3_600_000L,
                     force: Boolean = false): Refresh {
        val prefs = ctx.getSharedPreferences("main", android.content.Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        var changed = 0
        val renewed = ArrayList<String>()
        for (sub in ArrayList(subs)) {
            val wasBlocked = state(sub) != State.OK
            val key = "info_check_" + sub.id
            if (!force && now - prefs.getLong(key, 0L) < (if (wasBlocked) blockedEveryMs else okEveryMs)) continue
            val used = sub.trafficUsed
            val total = sub.trafficTotal
            val exp = sub.expireAt
            if (!refreshInfo(ctx, sub)) continue
            prefs.edit().putLong(key, now).apply()
            if (used != sub.trafficUsed || total != sub.trafficTotal || exp != sub.expireAt) changed++
            if (wasBlocked && state(sub) == State.OK) renewed.add(sub.name)
        }
        return Refresh(changed, renewed)
    }
}
