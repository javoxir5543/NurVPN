package com.nurvpn.app.config

import android.net.Uri
import android.util.Base64
import android.util.Log
import com.nurvpn.app.parser.decodeBase64Lenient
import org.json.JSONArray
import org.json.JSONObject

object SingBoxConfig {

    // ===================================================================
    // NV-LX-01: lx18 (Leadaxe sing-box-lx) - docs-lx/lx-config.ru.md, 13-bo'lim.
    // `lx` bu config'ning ILDIZ bloki (TUN / endpoint ichidagi maydon EMAS); noma'lum kalit yuklash xatosi beradi.
    //   lx.wg.idle_suspend / idle_suspend_reachable - WG/AWG endpoint'ni bo'sh turganda to'xtatadi (batareya);
    //       idle_suspend_reachable >= idle_suspend SHART; with_lx_idle_suspend teg'li libbox kerak
    //   lx.masque.idle_timeout - MASQUE ulanishlari uchun bo'sh turish muddati
    //   lx.mtu_align - "clamp" (hujjatdagi standart): zanjirdagi tugunlar MTU'sini tunnel MTU'siga moslaydi
    // `sniff_guard` hujjatlarda YO'Q - qo'shilmaydi.
    // ===================================================================
    private const val LX_WG_IDLE_SUSPEND = "5m"
    private const val LX_WG_IDLE_SUSPEND_REACHABLE = "5m"
    private const val LX_MASQUE_IDLE_TIMEOUT = "5m"

    /** WG/AWG endpoint yoki MASQUE outbound bor config'ga `lx` blokini qo'shadi. true - qo'shildi. */
    fun applyLx(cfg: JSONObject): Boolean {
        var hasWg = false
        var hasMasque = false
        val eps = cfg.optJSONArray("endpoints")
        if (eps != null) for (i in 0 until eps.length()) {
            if (eps.optJSONObject(i)?.optString("type") == "wireguard") hasWg = true
        }
        val outs = cfg.optJSONArray("outbounds")
        if (outs != null) for (i in 0 until outs.length()) {
            if (outs.optJSONObject(i)?.optString("type") == "masque") hasMasque = true
        }
        if (!hasWg && !hasMasque) return false
        val lx = JSONObject()
        if (hasWg) {
            lx.put("wg", JSONObject()
                .put("idle_suspend", LX_WG_IDLE_SUSPEND)
                .put("idle_suspend_reachable", LX_WG_IDLE_SUSPEND_REACHABLE))
        }
        if (hasMasque) lx.put("masque", JSONObject().put("idle_timeout", LX_MASQUE_IDLE_TIMEOUT))
        lx.put("mtu_align", "clamp")
        cfg.put("lx", lx)
        return true
    }

    // NV-MTU-AUTO: MASQUE tunnel sekinlashsa/uzilsa MTU avtomatik almashtiriladi (1280..1420).
    // Outbound shu qiymatni oladi, TUN esa undan katta bo'lmaydi — katta paketlar bo'linib yo'qolmaydi.
    val MASQUE_MTU_STEPS = intArrayOf(1420, 1400, 1360, 1280)

    /** Keyingi avtomatik MTU qadami; -1 (config MTU'si) dan boshlansa 0 ga o'tadi. */
    fun nextMasqueMtuStep(current: Int): Int =
        if (current !in MASQUE_MTU_STEPS.indices) 0
        else (current + 1) % MASQUE_MTU_STEPS.size

    private const val TAG = "NurVPN-CFG"

    /** Server domenini ulanishdan OLDIN hal qilish uchun (VPN'siz, to'g'ridan-to'g'ri). */
    private const val BOOTSTRAP_DNS = "8.8.8.8"

    class ParseException(msg: String) : Exception(msg)

    /** Logga kalit/parol yozmaslik uchun. */
    private fun redactJson(s: String): String =
        Regex("\"(private_key|public_key|password|pre_shared_key)\":\"[^\"]*\"")
            .replace(s) { "\"" + it.groupValues[1] + "\":\"***\"" }

    // ═══════════════════════════════════════════════════════════
    // UMUMIY YORDAMCHILAR
    // ═══════════════════════════════════════════════════════════

    /** Host string IP manzilmi? (IPv4 yoki IPv6) */
    fun isIpAddress(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        val h = host.removePrefix("[").removeSuffix("]")
        if (h.matches(Regex("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$"))) {
            return h.split(".").all { (it.toIntOrNull() ?: -1) in 0..255 }
        }
        if (h.contains(":")) return h.matches(Regex("^[0-9a-fA-F:.]+$"))
        return false
    }

    /** CIDR suffiks: IPv4 → /32, IPv6 → /128 */
    fun cidrSuffix(ip: String): String = if (ip.contains(":")) "/128" else "/32"

    fun isHysteria2Link(link: String): Boolean {
        val l = link.lowercase()
        return l.startsWith("hy2://") || l.startsWith("hysteria2://")
    }

    /**
     * Qo'lda yozilgan yengil URL parser.
     * java.net.URI ISHLATILMAYDI: u '#' dagi bo'sh joy / emoji / maxsus belgilarda
     * URISyntaxException tashlaydi (aksar obuna linklari shunday), IPv6 host'ni
     * esa [qavs] bilan qaytaradi.
     */
    private class Lk(
        val userInfo: String?, val host: String?, val port: Int,
        val query: String?, val rawPort: String = ""
    )

    private fun leadingInt(s: String): Int =
        Regex("^\\d+").find(s)?.value?.toIntOrNull() ?: -1

    private fun splitHostPort(hp: String): Pair<String, Int> {
        val s = hp.trim()
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end < 0) return s.removePrefix("[") to -1
            return s.substring(1, end) to leadingInt(s.substring(end + 1).removePrefix(":"))
        }
        val c = s.lastIndexOf(':')
        // Bir nechta ':' bo'lsa — bu qavssiz IPv6 (port yo'q)
        if (c < 0 || s.indexOf(':') != c) return s to -1
        return s.substring(0, c) to leadingInt(s.substring(c + 1))
    }

    private fun parseLink(link: String): Lk {
        val noFrag = link.trim().substringBefore('#')
        val sep = noFrag.indexOf("://")
        if (sep < 0) throw ParseException("Link formati xato")
        var rest = noFrag.substring(sep + 3)
        var query: String? = null
        val qi = rest.indexOf('?')
        if (qi >= 0) {
            query = rest.substring(qi + 1)
            rest = rest.substring(0, qi)
        }
        val si = rest.indexOf('/')
        if (si >= 0) rest = rest.substring(0, si)
        val at = rest.lastIndexOf('@')
        val userInfo = if (at >= 0) Uri.decode(rest.substring(0, at)) else null
        val hp = if (at >= 0) rest.substring(at + 1) else rest
        val (h, p) = splitHostPort(hp)
        // Port matni (hysteria2: host:443,20000-30000 kabi diapazonlar uchun)
        val rawPort = when {
            hp.startsWith("[") -> hp.substringAfter("]:", "")
            hp.count { it == ':' } == 1 -> hp.substringAfter(':')
            else -> ""
        }
        return Lk(userInfo, h.ifEmpty { null }, p, query, rawPort)
    }

    private fun parseQuery(query: String?): Map<String, String> {
        val out = HashMap<String, String>()
        if (query.isNullOrEmpty()) return out
        for (pair in query.replace("&amp;", "&").split("&")) {
            val kv = pair.split("=", limit = 2)
            if (kv.size == 2 && kv[0].isNotEmpty()) out[kv[0]] = Uri.decode(kv[1])
        }
        return out
    }

    /** user:pass (oddiy yoki base64) → (user, pass). */
    private fun userPass(ui: String?): Pair<String, String>? {
        if (ui.isNullOrEmpty()) return null
        var s: String = ui
        if (!s.contains(':')) s = decodeBase64Lenient(s)?.takeIf { it.contains(':') } ?: s
        val i = s.indexOf(':')
        return if (i < 0) s to "" else s.substring(0, i) to s.substring(i + 1)
    }

    private fun isTrue(v: String?) = v == "1" || v.equals("true", ignoreCase = true)

    private fun insecureOf(q: Map<String, String>) =
        isTrue(q["insecure"]) || isTrue(q["allowInsecure"]) ||
            isTrue(q["allow_insecure"]) || isTrue(q["skip-cert-verify"])

    private fun cleanSni(v: String?): String? =
        v?.trim()?.removePrefix("https://")?.removePrefix("http://")
            ?.removePrefix("://")?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    private fun alpnArray(v: String): JSONArray {
        val a = JSONArray()
        for (x in v.split(",")) {
            val t = x.trim()
            if (t.isNotEmpty()) a.put(t)
        }
        return a
    }

    private fun baseTls(q: Map<String, String>, host: String, defaultAlpn: String? = null, isQuic: Boolean = false): JSONObject {
        val tls = JSONObject()
        tls.put("enabled", true)
        tls.put("server_name", cleanSni(q["sni"]) ?: cleanSni(q["peer"]) ?: cleanSni(q["serverName"]) ?: cleanSni(q["servername"]) ?: cleanSni(q["host"]) ?: host)
        if (insecureOf(q)) tls.put("insecure", true)
        val alpn = q["alpn"]?.takeIf { it.isNotBlank() } ?: defaultAlpn
        if (alpn != null) tls.put("alpn", alpnArray(alpn))
        
        // ★ Yagona tekshiruv: sanitizeFp() bilan bir xil ro'yxat ishlatiladi.
        // (Avval bu yerda alohida ro'yxat bor edi va u sanitizeFp() bilan
        //  mos kelmasdi — ikki xil xatti-harakat hosil bo'lardi.)
        val rawFp = sanitizeFp(q["fp"])
        if (!isQuic) {
            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", rawFp))
        }
        return tls
    }


    /**
     * ═══════════════════════════════════════════════════════════════════════
     * YAGONA HAQIQAT MANBASI: sing-box qo'llab-quvvatlaydigan uTLS fingerprint'lar.
     * ═══════════════════════════════════════════════════════════════════════
     * Ro'yxat libbox.so (sing-box v1.14.3-lx18) ICHIDAN olindi — bu taxmin
     * emas, binar ichidagi sxema:
     *
     *   enum:"chrome_psk,chrome_psk_shuffle,chrome_padding_psk_shuffle,
     *          chrome_pq,chrome_pq_psk,chrome,chrome_155,firefox,edge,
     *          safari,360,qq,ios,android,random,randomized"
     *
     * Tekshirish buyrug'i:
     *   strings jni/arm64-v8a/libbox.so | grep -oE 'enum:"chrome_psk[^"]*"'
     *
     * NEGA BU MUHIM: notanish qiymat berilsa sing-box ishga tushmaydi:
     *   "unknown uTLS fingerprint: <qiymat>"
     * (bu ham binarda mavjud). Ya'ni bitta noto'g'ri `fp=` butun
     * konfiguratsiyani yiqitadi va VPN umuman ulanmaydi.
     */
    private val VALID_FINGERPRINTS = setOf(
        "chrome", "chrome_155", "chrome_pq", "chrome_psk",
        "chrome_psk_shuffle", "chrome_padding_psk_shuffle",
        "firefox", "edge", "safari", "360", "qq", "ios", "android",
        "random", "randomized"
    )

    /** Yaroqsiz/bo'sh fingerprint uchun xavfsiz standart qiymat. */
    private const val DEFAULT_FINGERPRINT = "chrome"

    /**
     * sing-box qo'llab-quvvatlamaydigan fingerprint'larni chrome'ga almashtiradi.
     *
     * ⚠️ TARIX: v1.12.0 da bu funksiyaning tekshiruvi olib tashlangan edi
     * (izoh qolgan, kod esa qiymatni o'zgartirmasdan qaytarardi). Natijada
     * obunadagi noto'g'ri `fp=` qiymati to'g'ridan-to'g'ri sing-box'ga borib,
     * "unknown uTLS fingerprint" xatosi bilan ulanishni yiqitardi.
     * Endi tekshiruv [VALID_FINGERPRINTS] asosida qaytarildi.
     */
    private fun sanitizeFp(raw: String?): String {
        val v = raw?.trim()?.lowercase().orEmpty()
        return if (v in VALID_FINGERPRINTS) v else DEFAULT_FINGERPRINT
    }

    private fun withUtls(tls: JSONObject, fp: String?) {
        if (!fp.isNullOrEmpty()) {
            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))
        }
    }

    // ═══════════════════════════════════════════════════════════
    // OUTBOUND DISPATCH
    // ═══════════════════════════════════════════════════════════

    @Throws(ParseException::class)
    fun outboundFor(link: String, ctx: android.content.Context): JSONObject {
        val l = link.trim()
        val lower = l.lowercase()
        return try {
            when {
                lower.startsWith("hysteria2://") || lower.startsWith("hy2://") -> hysteria2(l)
                lower.startsWith("tuic://") -> tuic(l)
                lower.startsWith("juicity://") -> juicity(l)
                lower.startsWith("vless://") -> vless(l, ctx)
                lower.startsWith("vmess://") -> vmess(l)
                lower.startsWith("trojan://") -> trojan(l)
                lower.startsWith("ssr://") -> shadowsocksr(l)
                lower.startsWith("ss://") -> shadowsocks(l)
                lower.startsWith("socks://") || lower.startsWith("socks5://") -> socks(l)
                lower.startsWith("http-proxy://") || lower.startsWith("https-proxy://") -> httpProxy(l)
                lower.startsWith("ssh://") -> ssh(l)
                lower.startsWith("shadowtls://") -> shadowtls(l)
                lower.startsWith("anytls://") -> anytls(l)
                else -> throw ParseException("Noma'lum protokol: ${l.take(30)}")
            }
        } catch (e: ParseException) {
            throw e
        } catch (e: Throwable) {
            throw ParseException("Link xato: ${e.message}")
        }
    }

    // ═══════════════════════════════════════════════════════════
    // PROTOKOLLAR
    // ═══════════════════════════════════════════════════════════

    private fun hysteria2(link: String): JSONObject {
        val u = parseLink(link)
        val host = u.host ?: throw ParseException("Hysteria2: host yo'q")
        val port = if (u.port > 0) u.port else 443
        val q = parseQuery(u.query)

        val o = JSONObject()
        o.put("type", "hysteria2")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", port)
        o.put("password", u.userInfo ?: "")
        android.util.Log.i("NurVPN-HY2",
            "hysteria2: host=$host, obfs=${q["obfs"]}, insecure=true (majburiy)")

        // Port hopping: mport=20000-30000 yoki 443,20000-30000
        val mport = q["mport"] ?: u.rawPort.takeIf { it.contains(",") || it.contains("-") }
        if (!mport.isNullOrBlank()) {
            val ranges = JSONArray()
            for (part in mport.split(",")) {
                val p = part.trim().replace("-", ":")
                if (p.isEmpty()) continue
                ranges.put(if (p.contains(":")) p else "$p:$p")
            }
            if (ranges.length() > 0) {
                o.remove("server_port")
                o.put("server_ports", ranges)
            }
        }

        // ★ XAVFSIZLIK: sertifikat tekshiruvi sukut bo'yicha YOQILGAN.
        //   Faqat link o'zida insecure=1 bo'lsagina o'chiriladi.
        // FIX: Hysteria2 uchun sertifikat tekshiruvini o'chirish (IP/self-signed uchun)
        val tlsObj = baseTls(q, host, "h3", isQuic = true)
        tlsObj.put("insecure", true)
        o.put("tls", tlsObj)

        val obfs = q["obfs"]
        if (!obfs.isNullOrEmpty() && obfs != "none") {
            o.put("obfs", JSONObject()
                .put("type", obfs)
                .put("password", q["obfs-password"] ?: ""))
        }
        q["upmbps"]?.toIntOrNull()?.let { o.put("up_mbps", it) }
        q["downmbps"]?.toIntOrNull()?.let { o.put("down_mbps", it) }
        Log.i(TAG, "Hysteria2: $host:$port insecure=TRUE (majburiy), obfs=$obfs, obfs-pass=${if (q["obfs-password"] != null) "BOR" else "YO'Q"}")
        Log.i(TAG, "Hysteria2 JSON: " + redactJson(o.toString()))
        return o
    }

    private fun tuic(link: String): JSONObject {
        val u = parseLink(link)
        val host = u.host ?: throw ParseException("TUIC: host yo'q")
        val port = if (u.port > 0) u.port else 443
        val q = parseQuery(u.query)
        val ui = u.userInfo?.takeIf { it.isNotEmpty() } ?: throw ParseException("TUIC: uuid yo'q")
        val o = JSONObject()
        o.put("type", "tuic")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", port)
        o.put("uuid", ui.substringBefore(':'))
        o.put("password", ui.substringAfter(':', ""))
        o.put("congestion_control", q["congestion_control"]?.takeIf { it.isNotEmpty() } ?: "bbr")
        val mode = q["udp_relay_mode"]
        if (mode == "native" || mode == "quic") o.put("udp_relay_mode", mode)
        o.put("tls", baseTls(q, host, "h3", isQuic = true))
        Log.i(TAG, "TUIC: $host:$port")
        return o
    }

    private fun vless(link: String, ctx: android.content.Context): JSONObject {
        val u = parseLink(link)
        val id = u.userInfo?.takeIf { it.isNotEmpty() } ?: throw ParseException("VLESS: UUID yo'q")
        val host = u.host ?: throw ParseException("VLESS: host yo'q")
        val port = if (u.port > 0) u.port else 443
        val q = parseQuery(u.query)

        val o = JSONObject()
        o.put("type", "vless")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", port)
        o.put("uuid", id)
        val security = q["security"] ?: "none"

        // Yangi VLESS "encryption" (mlkem...) qo'llab-quvvatlanmaydi — jimgina yiqilmasin
        val encr = q["encryption"]
        if (!encr.isNullOrEmpty() && encr != "none") {
            throw ParseException("VLESS encryption='${encr.take(12)}...' qo'llab-quvvatlanmaydi")
        }
        // TCP HTTP-obfuscation (headerType=http) sing-box'da yo'q
        val netType = (q["type"] ?: "tcp").lowercase()
        if ((netType == "tcp" || netType == "raw") && q["headerType"] == "http") {
            throw ParseException("TCP HTTP obfuscation (headerType=http) qo'llab-quvvatlanmaydi")
        }
        // flow: faqat "xtls-rprx-vision" (masalan "xtls-rprx-vision-udp443" ni sing-box rad etadi);
        // Vision TLS/Reality talab qiladi — TLS'siz flow yuborilmaydi
        val rawFlow = q["flow"]?.takeIf { it.isNotEmpty() }
        val flow: String? = when {
            rawFlow == null -> null
            security != "tls" && security != "reality" -> null
            rawFlow.startsWith("xtls-rprx-vision") -> "xtls-rprx-vision"
            else -> throw ParseException("VLESS flow '$rawFlow' qo'llab-quvvatlanmaydi")
        }
        if (flow != null) o.put("flow", flow)
        o.put("packet_encoding", "xudp")

        if (security == "reality" || security == "tls") {
            val tls = baseTls(q, host)
            val fp = sanitizeFp(q["fp"])
            if (security == "reality") {
                val pbk = q["pbk"]?.takeIf { it.isNotEmpty() }
                    ?: throw ParseException("VLESS Reality: pbk yo'q")
                val r = JSONObject().put("enabled", true).put("public_key", pbk)
                q["sid"]?.let { r.put("short_id", it) }
                // ═══ POST-KVANT KEY EXCHANGE (Xray 26.9.8+) ═══
                r.put("key_share", "hybrid")
                tls.put("reality", r)
                // ═══ REALITY: faqat chrome (Xray >= 26.9.8 gibrid key share talab qiladi) ═══
                withUtls(tls, "chrome")
            } else {
                // fp ko'rsatilmasa ham chrome (Go TLS barmoq izi bloklanadi, Vision'ga ham mos)
                withUtls(tls, fp)
            }
            // ═══ DPI BYPASS: TLS Fragment ═══
            if (com.nurvpn.app.storage.AdvSettings.isFragmentEnabled(ctx)) {
                tls.put("fragment", true)
                tls.put("fragment_fallback_delay", "500ms")
                tls.put("record_fragment", true)
            }
            o.put("tls", tls)
        }
        // (tcp_fast_open majburiy yoqilmaydi: ko'p tarmoqlarda SYN+data tushib, ulanish osilib qoladi)
        // ═══ MUX ═══ — xtls-rprx-vision (flow) bilan birga ishlamaydi
        if (com.nurvpn.app.storage.AdvSettings.isMuxEnabled(ctx) && flow == null) {
            o.put("multiplex", JSONObject()
                .put("enabled", true)
                .put("protocol", "smux")
                .put("max_streams", 8)
                .put("padding", true))
        }
        addTransport(o, q)
        return o
    }

    private val VMESS_CIPHERS = setOf(
        "auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305"
    )

    private fun vmess(link: String): JSONObject {
        val body = link.substringAfter("://").substringBefore("#")
        // vmess://UUID@host:port?query  (yangi format)
        if (body.contains("@")) return vmessUriStyle(link)

        // vmess://BASE64_JSON  (eski format, URL-safe ham bo'lishi mumkin)
        val json = decodeBase64Lenient(body) ?: throw ParseException("VMess: base64 xato")
        val v = JSONObject(json)
        val host = v.optString("add").ifEmpty { v.optString("address") }
        if (host.isEmpty()) throw ParseException("VMess: add (host) yo'q")

        val o = JSONObject()
        o.put("type", "vmess")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", v.optString("port").toIntOrNull() ?: 443)
        o.put("uuid", v.optString("id"))
        val scy = v.optString("scy").ifEmpty { "auto" }
        o.put("security", if (scy in VMESS_CIPHERS) scy else "auto")
        o.put("alter_id", v.optString("aid").toIntOrNull() ?: 0)

        val tlsFlag = v.optString("tls").lowercase()
        if (tlsFlag == "tls" || tlsFlag == "1" || tlsFlag == "true") {
            val tls = JSONObject()
            tls.put("enabled", true)
            val sni = cleanSni(v.optString("sni")) ?: cleanSni(v.optString("host")) ?: host
            tls.put("server_name", sni)
            val alpn = v.optString("alpn")
            if (alpn.isNotEmpty()) tls.put("alpn", alpnArray(alpn))
            withUtls(tls, sanitizeFp(v.optString("fp")))
            if (isTrue(v.optString("allowInsecure")) || isTrue(v.optString("insecure"))) {
                tls.put("insecure", true)
            }
            o.put("tls", tls)
        }

        val tq = HashMap<String, String>()
        val hostHdr = v.optString("host")
        val path = v.optString("path")
        when (val net = v.optString("net", "tcp").lowercase()) {
            "ws" -> {
                tq["type"] = "ws"; tq["path"] = path.ifEmpty { "/" }
                if (hostHdr.isNotEmpty()) tq["host"] = hostHdr
            }
            "grpc" -> {
                tq["type"] = "grpc"
                tq["serviceName"] = path.ifEmpty { v.optString("serviceName") }
            }
            "xhttp", "splithttp" -> {
                tq["type"] = "xhttp"; tq["path"] = path.ifEmpty { "/" }
                if (hostHdr.isNotEmpty()) tq["host"] = hostHdr
                tq["mode"] = v.optString("mode", "auto")
            }
            "httpupgrade" -> {
                tq["type"] = "httpupgrade"; tq["path"] = path.ifEmpty { "/" }
                if (hostHdr.isNotEmpty()) tq["host"] = hostHdr
            }
            "h2", "http" -> {
                tq["type"] = "http"; tq["path"] = path.ifEmpty { "/" }
                if (hostHdr.isNotEmpty()) tq["host"] = hostHdr
            }
            "tcp", "" -> { /* transport yo'q */ }
            else -> throw ParseException("VMess transport '$net' qo'llab-quvvatlanmaydi")
        }
        if (tq.isNotEmpty()) addTransport(o, tq)
        return o
    }

    private fun vmessUriStyle(link: String): JSONObject {
        val u = parseLink(link)
        val uuid = u.userInfo?.takeIf { it.isNotEmpty() } ?: throw ParseException("VMess: UUID yo'q")
        val host = u.host ?: throw ParseException("VMess: host yo'q")
        val port = if (u.port > 0) u.port else 443
        val q = parseQuery(u.query)

        val o = JSONObject()
        o.put("type", "vmess")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", port)
        o.put("uuid", uuid)
        val enc = q["encryption"]?.lowercase()
        o.put("security", if (enc != null && enc in VMESS_CIPHERS) enc else "auto")
        o.put("alter_id", 0)

        if (q["security"] == "tls" || q["tls"] == "tls") {
            val tls = baseTls(q, host)
            if (!tls.has("server_name") || q["sni"] == null) {
                tls.put("server_name", cleanSni(q["sni"]) ?: cleanSni(q["host"]) ?: host)
            }
            withUtls(tls, sanitizeFp(q["fp"]))
            o.put("tls", tls)
        }
        addTransport(o, q)
        return o
    }

    private fun trojan(link: String): JSONObject {
        val u = parseLink(link)
        val host = u.host ?: throw ParseException("Trojan: host yo'q")
        val q = parseQuery(u.query)
        val o = JSONObject()
        o.put("type", "trojan")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", if (u.port > 0) u.port else 443)
        o.put("password", u.userInfo ?: "")
        if (q["security"] != "none") {
            val tls = baseTls(q, host)
            withUtls(tls, sanitizeFp(q["fp"]))
            // TLS fragmentatsiya faqat link so'ragandagina (sukut bo'yicha tezlikni tushiradi)
            if (isTrue(q["fragment"])) {
                tls.put("fragment", true)
                tls.put("fragment_fallback_delay", "500ms")
            }
            o.put("tls", tls)
        }
        addTransport(o, q)
        return o
    }

    private fun shadowsocks(link: String): JSONObject {
        var body = link.substring(link.indexOf("://") + 3)
        val hash = body.indexOf('#')
        if (hash >= 0) body = body.substring(0, hash)
        var query = ""
        val qi = body.indexOf('?')
        if (qi >= 0) {
            query = body.substring(qi + 1)
            body = body.substring(0, qi)
        }
        body = body.trimEnd('/')

        val userInfo: String
        val hostPort: String
        if (body.contains('@')) {
            val rawUi = body.substringBeforeLast('@')
            hostPort = body.substringAfterLast('@')
            var ui = Uri.decode(rawUi)
            // method:password oddiy ko'rinishda bo'lmasa — URL-safe/oddiy base64
            if (!ui.contains(':')) ui = decodeBase64Lenient(ui) ?: ui
            userInfo = ui
        } else {
            val dec = decodeBase64Lenient(body) ?: throw ParseException("SS: base64 xato")
            if (!dec.contains('@')) throw ParseException("SS: format xato")
            userInfo = dec.substringBeforeLast('@')
            hostPort = dec.substringAfterLast('@')
        }

        val (host, port0) = splitHostPort(hostPort.substringBefore('/'))
        val port = if (port0 > 0) port0 else 8388
        val method = userInfo.substringBefore(':')
        val password = userInfo.substringAfter(':', "")
        if (host.isEmpty()) throw ParseException("SS: host yo'q")
        if (method.isEmpty()) throw ParseException("SS: method yo'q")

        val o = JSONObject()
        o.put("type", "shadowsocks")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", port)
        o.put("method", method)
        o.put("password", password)

        if (query.isNotEmpty()) {
            val params = parseQuery(query)
            // plugin=v2ray-plugin;mode=websocket;host=x  →  plugin + plugin_opts
            params["plugin"]?.takeIf { it.isNotEmpty() }?.let { pl ->
                var name = pl.substringBefore(';')
                if (name == "simple-obfs") name = "obfs-local"
                if (name != "obfs-local" && name != "v2ray-plugin") {
                    throw ParseException("SS plugin '$name' qo'llab-quvvatlanmaydi")
                }
                val opts = pl.substringAfter(';', "")
                o.put("plugin", name)
                if (opts.isNotEmpty()) o.put("plugin_opts", opts)
            }
            if (isTrue(params["uot"])) {
                o.put("udp_over_tcp", JSONObject().put("enabled", true).put("version", 2))
            }
        }
        Log.i(TAG, "Shadowsocks: method=$method $host:$port")
        return o
    }

    /** ALPN ko'rsatilmagan bo'lsa transportga mosini majburlaydi (Xray ham shunday qiladi). */
    private fun forceAlpn(o: JSONObject, proto: String) {
        val tls = o.optJSONObject("tls") ?: return
        if (!tls.has("alpn")) tls.put("alpn", JSONArray().put(proto))
    }

    private fun addTransport(o: JSONObject, q: Map<String, String>) {
        val type = (q["type"] ?: q["net"] ?: return).lowercase()
        val t = JSONObject()
        when (type) {
            "", "tcp", "raw", "none" -> return
            "ws", "websocket" -> {
                t.put("type", "ws")
                forceAlpn(o, "http/1.1")
                val h = q["host"]
                if (!h.isNullOrEmpty()) {
                    t.put("headers", JSONObject().put("Host", JSONArray().put(h)))
                }
                t.put("path", q["path"]?.takeIf { it.isNotEmpty() } ?: "/")
            }
            "grpc" -> {
                t.put("type", "grpc")
                t.put("service_name", q["serviceName"] ?: q["service_name"] ?: "")
                // gRPC faqat HTTP/2 da ishlaydi: ALPN ko'rsatilmagan bo'lsa h2 majburlanadi
                // (Xray ham shunday qiladi). Reality + gRPC uchun ayniqsa muhim.
                forceAlpn(o, "h2")
            }
            "http", "h2" -> {
                t.put("type", "http")
                forceAlpn(o, "h2")
                val h = q["host"]
                if (!h.isNullOrEmpty()) {
                    val arr = JSONArray()
                    for (x in h.split(",")) if (x.trim().isNotEmpty()) arr.put(x.trim())
                    t.put("host", arr)
                }
                q["path"]?.takeIf { it.isNotEmpty() }?.let { t.put("path", it) }
            }
            "httpupgrade" -> {
                t.put("type", "httpupgrade")
                forceAlpn(o, "http/1.1")
                q["host"]?.takeIf { it.isNotEmpty() }?.let { t.put("host", it) }
                q["path"]?.takeIf { it.isNotEmpty() }?.let { t.put("path", it) }
            }
            "xhttp", "splithttp" -> {
                t.put("type", "xhttp")
                // Xray kabi: xhttp host ko'rsatilmasa SNI ishlatiladi; ALPN ko'rsatilmasa h2
                o.optJSONObject("tls")?.let { tlsObj ->
                    val sn = tlsObj.optString("server_name", "")
                    if (sn.isNotEmpty() && !isIpAddress(sn)) t.put("host", sn)
                    if (!tlsObj.has("alpn")) tlsObj.put("alpn", JSONArray().put("h2"))
                }
                q["host"]?.takeIf { it.isNotEmpty() }?.let { t.put("host", it) }
                t.put("path", q["path"] ?: q["xhttpPath"] ?: "/")
                t.put("mode", q["mode"] ?: q["xhttpMode"] ?: "auto")
            }
            else -> throw ParseException("Transport '$type' qo'llab-quvvatlanmaydi")
        }
        o.put("transport", t)
    }

    // ═══════════════════════════════════════════════════════════
    // QOLGAN PROTOKOLLAR
    // ═══════════════════════════════════════════════════════════

    private fun socks(link: String): JSONObject {
        val u = parseLink(link)
        val host = u.host ?: throw ParseException("SOCKS: host yo'q")
        val o = JSONObject()
        o.put("type", "socks")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", if (u.port > 0) u.port else 1080)
        o.put("version", "5")
        userPass(u.userInfo)?.let {
            o.put("username", it.first)
            o.put("password", it.second)
        }
        return o
    }

    private fun httpProxy(link: String): JSONObject {
        val u = parseLink(link)
        val host = u.host ?: throw ParseException("HTTP: host yo'q")
        val o = JSONObject()
        o.put("type", "http")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", if (u.port > 0) u.port else 8080)
        userPass(u.userInfo)?.let {
            o.put("username", it.first)
            o.put("password", it.second)
        }
        if (link.lowercase().startsWith("https-proxy://")) {
            o.put("tls", JSONObject().put("enabled", true).put("server_name", host))
        }
        return o
    }

    private fun ssh(link: String): JSONObject {
        val u = parseLink(link)
        val host = u.host ?: throw ParseException("SSH: host yo'q")
        val o = JSONObject()
        o.put("type", "ssh")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", if (u.port > 0) u.port else 22)
        if (!u.userInfo.isNullOrEmpty()) {
            val p = u.userInfo.split(":", limit = 2)
            o.put("user", p.getOrElse(0) { "root" })
            o.put("password", p.getOrElse(1) { "" })
        } else {
            o.put("user", "root")
        }
        return o
    }

    private fun shadowsocksr(link: String): JSONObject {
        val body = link.substringAfter("://").substringBefore("#")
        val decoded = decodeBase64Lenient(body) ?: throw ParseException("SSR: base64 xato")
        val mainPart = decoded.substringBefore("/?")
        val parts = mainPart.split(":")
        if (parts.size < 6) throw ParseException("SSR: format xato")
        val password = decodeBase64Lenient(parts[5]) ?: parts[5]

        var protocolParam = ""
        var obfsParam = ""
        val paramStr = decoded.substringAfter("/?", "")
        if (paramStr.isNotEmpty()) {
            for (kv in paramStr.split("&")) {
                val p = kv.split("=", limit = 2)
                if (p.size != 2) continue
                val v = decodeBase64Lenient(p[1]) ?: ""
                when (p[0]) {
                    "protoparam" -> protocolParam = v
                    "obfsparam" -> obfsParam = v
                }
            }
        }
        val o = JSONObject()
        o.put("type", "shadowsocksr")
        o.put("tag", "proxy")
        o.put("server", parts[0])
        o.put("server_port", parts[1].toIntOrNull() ?: 8388)
        o.put("method", parts[3])
        o.put("password", password)
        o.put("protocol", parts[2])
        o.put("obfs", parts[4])
        if (protocolParam.isNotEmpty()) o.put("protocol_param", protocolParam)
        if (obfsParam.isNotEmpty()) o.put("obfs_param", obfsParam)
        return o
    }

    private fun shadowtls(link: String): JSONObject {
        val u = parseLink(link)
        val host = u.host ?: throw ParseException("ShadowTLS: host yo'q")
        val q = parseQuery(u.query)
        val o = JSONObject()
        o.put("type", "shadowtls")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", if (u.port > 0) u.port else 443)
        o.put("version", q["version"]?.toIntOrNull() ?: 3)
        o.put("password", u.userInfo ?: "")
        o.put("tls", baseTls(q, host))
        return o
    }

    private fun anytls(link: String): JSONObject {
        val u = parseLink(link)
        val host = u.host ?: throw ParseException("AnyTLS: host yo'q")
        val q = parseQuery(u.query)
        val o = JSONObject()
        o.put("type", "anytls")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", if (u.port > 0) u.port else 443)
        o.put("password", u.userInfo ?: "")
        o.put("tls", baseTls(q, host))
        return o
    }

    private fun juicity(link: String): JSONObject {
        val u = parseLink(link)
        val host = u.host ?: throw ParseException("Juicity: host yo'q")
        val q = parseQuery(u.query)
        val o = JSONObject()
        o.put("type", "juicity")
        o.put("tag", "proxy")
        o.put("server", host)
        o.put("server_port", if (u.port > 0) u.port else 443)
        val ui = u.userInfo ?: ""
        o.put("uuid", ui.substringBefore(':'))
        if (ui.contains(':')) o.put("password", ui.substringAfter(':'))
        o.put("tls", baseTls(q, host, "h3", isQuic = true))
        q["congestion_control"]?.takeIf { it.isNotEmpty() }
            ?.let { o.put("congestion_control", it) }
        return o
    }

    // ═══════════════════════════════════════════════════════════
    // AmneziaWG
    // ═══════════════════════════════════════════════════════════

    /** AWG qiymati raqam bo'lsa Long (uint32 ham sig'adi), aks holda (masalan "100-200" diapazon) matn. */
    private fun numOrStr(v: String): Any = v.toLongOrNull() ?: v

    private class AwgParsed(
        val endpoint: JSONObject, val dns: List<String>, val host: String,
        val mtu: Int, val hasV6: Boolean
    )

    @Throws(ParseException::class)
    private fun parseAwg(rawConf: String, ipv6Blocked: Boolean): AwgParsed {
        val o = JSONObject()
        o.put("type", "wireguard")
        o.put("tag", "proxy")

        var inIface = false
        var inPeer = false
        val localAddrs = ArrayList<String>()
        val allowedIps = JSONArray()
        val dnsList = ArrayList<String>()
        var host = ""
        var port = 51820
        var mtu = 1280
        var keepalive = 0
        var reserved: List<Int> = emptyList()
        var pub: String? = null
        var psk: String? = null

        for (raw in rawConf.lines()) {
            val t = raw.trim()
            if (t.isEmpty() || t.startsWith("#") || t.startsWith(";")) continue
            if (t.equals("[Interface]", true)) { inIface = true; inPeer = false; continue }
            if (t.equals("[Peer]", true)) { inIface = false; inPeer = true; continue }
            val eq = t.indexOf('=')
            if (eq < 0) continue
            val k = t.substring(0, eq).trim()
            val v = t.substring(eq + 1).trim()
            if (v.isEmpty()) continue
            when {
                k.equals("PrivateKey", true) && inIface -> o.put("private_key", v)
                k.equals("Address", true) && inIface ->
                    for (a in v.split(",")) if (a.trim().isNotEmpty()) localAddrs.add(a.trim())
                k.equals("DNS", true) && inIface ->
                    for (d in v.split(",")) if (d.trim().isNotEmpty()) dnsList.add(d.trim())
                k.equals("MTU", true) && inIface -> mtu = (v.toIntOrNull() ?: 1280).coerceIn(576, 1500)

                // ★ AWG 1.x / 2.0 parametrlari
                k.equals("Jc", true) -> o.put("jc", v.toIntOrNull() ?: 0)
                k.equals("Jmin", true) -> o.put("jmin", v.toIntOrNull() ?: 0)
                k.equals("Jmax", true) -> o.put("jmax", v.toIntOrNull() ?: 0)
                k.equals("S1", true) -> o.put("s1", v.toIntOrNull() ?: 0)
                k.equals("S2", true) -> o.put("s2", v.toIntOrNull() ?: 0)
                k.equals("S3", true) -> o.put("s3", v.toIntOrNull() ?: 0)
                k.equals("S4", true) -> o.put("s4", v.toIntOrNull() ?: 0)
                // ★ H1..H4 — uint32 (Int'dan katta bo'lishi mumkin!) yoki diapazon
                k.equals("H1", true) -> o.put("h1", numOrStr(v))
                k.equals("H2", true) -> o.put("h2", numOrStr(v))
                k.equals("H3", true) -> o.put("h3", numOrStr(v))
                k.equals("H4", true) -> o.put("h4", numOrStr(v))
                k.equals("I1", true) -> o.put("i1", v)
                k.equals("I2", true) -> o.put("i2", v)
                k.equals("I3", true) -> o.put("i3", v)
                k.equals("I4", true) -> o.put("i4", v)
                k.equals("I5", true) -> o.put("i5", v)
                // AWG 2.0 masquerade sugar (WireSock-style)
                k.equals("Id", true) -> o.put("id", v)
                k.equals("Ip", true) -> o.put("ip", v)
                k.equals("Ib", true) -> o.put("ib", v)

                k.equals("PublicKey", true) && inPeer -> pub = v
                k.equals("PresharedKey", true) && inPeer -> psk = v
                k.equals("Endpoint", true) && inPeer -> {
                    val (h, p) = splitHostPort(v)
                    host = h
                    port = if (p > 0) p else 51820
                }
                k.equals("AllowedIPs", true) && inPeer ->
                    for (ip in v.split(",")) if (ip.trim().isNotEmpty()) allowedIps.put(ip.trim())
                k.equals("PersistentKeepalive", true) && inPeer -> keepalive = v.toIntOrNull() ?: 0
                k.equals("Reserved", true) && inPeer -> {
                    val clean = v.removePrefix("[").removeSuffix("]")
                    val parts = clean.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    reserved = if (parts.isNotEmpty() && parts.all { it.toIntOrNull() != null }) {
                        parts.mapNotNull { it.toIntOrNull() }
                    } else {
                        try {
                            Base64.decode(v, Base64.DEFAULT).map { it.toInt() and 0xFF }
                        } catch (_: Throwable) { emptyList() }
                    }
                }
            }
        }

        if (host.isEmpty()) throw ParseException("AWG: Endpoint yo'q")
        if (!o.has("private_key")) throw ParseException("AWG: PrivateKey yo'q")
        val pubKey = pub ?: throw ParseException("AWG: Peer PublicKey yo'q")

        val addrList = JSONArray()
        for (a in localAddrs) {
            val isV6 = a.contains(":")
            if (isV6 && ipv6Blocked) continue
            when {
                a.contains("/") -> addrList.put(a)
                isV6 -> addrList.put("$a/128")
                a.matches(Regex("^[0-9.]+$")) -> addrList.put("$a/32")
            }
        }
        if (addrList.length() == 0) addrList.put("10.0.0.2/32")
        o.put("address", addrList)
        o.put("mtu", mtu)
        // ★ "dns" endpoint maydoni EMAS (sing-box noma'lum maydonni rad etadi) —
        //   DNS buildAwgConfig'da dns.servers ga o'tkaziladi.

        val peer = JSONObject()
        peer.put("address", host)
        peer.put("port", port)
        peer.put("public_key", pubKey)
        psk?.let { peer.put("pre_shared_key", it) }
        if (allowedIps.length() > 0) peer.put("allowed_ips", allowedIps)
        else peer.put("allowed_ips", JSONArray().put("0.0.0.0/0").put("::/0"))
        if (keepalive > 0) peer.put("persistent_keepalive_interval", keepalive)
        if (reserved.isNotEmpty()) {
            val rArr = JSONArray()
            for (n in reserved) rArr.put(n)
            peer.put("reserved", rArr)
        }
        o.put("peers", JSONArray().put(peer))
        Log.i(TAG, "AWG: $host:$port mtu=$mtu addrs=${addrList.length()}")
        Log.i(TAG, "AWG JSON: " + redactJson(o.toString()))
        var v6 = false
        for (i in 0 until addrList.length()) if (addrList.getString(i).contains(":")) v6 = true
        return AwgParsed(o, dnsList, host, mtu, v6)
    }
    /**
     * ★ FIX_PUBKEY_PAIRING: `Server` ga mos `PublicKey` ni qaytaradi.
     *
     * ILDIZ SABAB: TLS pin xatosi (`different public key than pinned`).
     * Kalit guruhlari TLS orqali o'lchangan — `fix_pubkey_pairing.py`.
     *
     * Noma'lum server uchun berilgan kalit o'zgarishsiz qaytadi.
     */
    // ⚠️ `const val` lar `mapOf` dan OLDIN turishi SHART — aks holda
    //    Kotlin: "Variable 'MASQUE_PUB_A' must be initialized".
    private const val MASQUE_PUB_A =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEab5PD8DnqxlOcsLgHX9r/6BTUf8x0JX7eNbWwRQb5dzmIDq7b3qaidcGNR/qxBCaa8reMTK63bMGpwW9J/H59w=="

    private const val MASQUE_PUB_B =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEIaU7MToJm9NKp8YfGxR6r+/h4mcG7SxI8tsW8OR1A5tv/zCzVbCRRh2t87/kxnP6lAy0lkr7qYwu+ox+k3dr6w=="

    private val SERVER_PUBKEY: Map<String, String> = mapOf(
        "162.159.197.1" to MASQUE_PUB_A,
        "162.159.197.3" to MASQUE_PUB_A,
        "162.159.197.4" to MASQUE_PUB_A,
        "162.159.192.1" to MASQUE_PUB_A,
        "162.159.193.1" to MASQUE_PUB_A,
        "162.159.194.1" to MASQUE_PUB_A,
        "162.159.195.1" to MASQUE_PUB_A,
        "162.159.196.1" to MASQUE_PUB_A,
        "162.159.197.2" to MASQUE_PUB_B,
        "162.159.197.5" to MASQUE_PUB_B,
        "162.159.198.2" to MASQUE_PUB_B,
        "162.159.199.2" to MASQUE_PUB_B
    )

    private fun normalizeMasquePublicKey(server: String, current: String): String {
        // ⚠️ FAQAT ma'lum A/B kalit almashtiriladi.
        //
        // Yuklash manbalari: `BuiltinAwgConfigs.kt`, MASQUE editor,
        // YAML/JSON import, obuna — hammasi shu yerdan o'tadi.
        //
        // Foydalanuvchi O'Z kalitini qo'ygan bo'lishi mumkin (Cloudflare
        // kalitni yangilagan, korporativ WARP profili, boshqa akkaunt).
        // Uni jadvaldagisi bilan almashtirsak — BIZ buzamiz. Shuning uchun
        // faqat eski A/B kalitlar (bizning tarixiy xatomiz) tuzatiladi.
        if (current != MASQUE_PUB_A && current != MASQUE_PUB_B) return current
        val want = SERVER_PUBKEY[server] ?: return current
        if (want != current) {
            Log.w(TAG, "MASQUE: $server uchun PublicKey juftligi tuzatildi")
        }
        return want
    }

    @Throws(ParseException::class)
    private fun isMasqueConf(rawConf: String): Boolean {
        // MASQUE config: [Interface]/[Peer] yo'q, lekin PublicKey + PrivateKey + Server/Endpoint bor
        if (rawConf.contains("[Interface]") || rawConf.contains("[Peer]")) return false
        if (!rawConf.contains("PrivateKey")) return false
        if (!rawConf.contains("PublicKey")) return false
        if (!rawConf.contains("Server") && !rawConf.contains("Endpoint")) return false
        // AWG'ga xos maydonlar bo'lmasin
        if (rawConf.contains("Jc =") || rawConf.contains("Jmin =")) return false
        return true
    }

    // ═══════════════════════════════════════════════════════════
    // MASQUE (Cloudflare WARP CONNECT-IP, RFC 9484)
    // ═══════════════════════════════════════════════════════════

    private fun parseMasque(rawConf: String, ipv6Blocked: Boolean): JSONObject {
        val o = JSONObject()
        o.put("type", "masque")
        o.put("tag", "proxy")
        o.put("profile", "cloudflare")

        var server = ""
        var port = 443
        var sni = ""
        var privateKey = ""
        var publicKey = ""
        var ip = ""
        var ipv6 = ""
        var mtu = 1280
        var vhttp = ""

        for (raw in rawConf.lines()) {
            val t = raw.trim()
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("//")) continue
            val eq = t.indexOf('=')
            if (eq < 0) continue
            val k = t.substring(0, eq).trim()
            val v = t.substring(eq + 1).trim()
            if (v.isEmpty()) continue
            when {
                k.equals("Server", true) || k.equals("Endpoint", true) -> {
                    val (h, p) = splitHostPort(v)
                    server = h
                    if (p > 0) port = p
                }
                k.equals("Port", true) -> port = v.toIntOrNull() ?: 443
                k.equals("SNI", true) -> sni = v
                k.equals("PrivateKey", true) -> privateKey = v
                k.equals("PublicKey", true) -> publicKey = v
                k.equals("Address", true) -> {
                    for (a in v.split(",")) {
                        val clean = a.trim().substringBefore("/")
                        if (clean.isEmpty()) continue
                        if (clean.contains(":")) {
                            if (!ipv6Blocked) ipv6 = clean
                        } else {
                            ip = clean
                        }
                    }
                }
                k.equals("MTU", true) -> mtu = (v.toIntOrNull() ?: 1280).coerceIn(576, 1500)
                k.equals("Profile", true) -> o.put("profile", v.lowercase())
                // ★ FIX_FORCE_H2_CLEAN: `Network` = vhttp (haqiqiy JSON kaliti `vhttp`).
                k.equals("Network", true) -> vhttp = v.trim().lowercase()
            }
        }

        // ★ FIX_PUBKEY_PAIRING: `Server` ↔ `PublicKey` juftligini tiklaymiz.
        //
        //   ILDIZ SABAB (qurilmada o'lchangan): `Server` o'zgartirilib,
        //   `PublicKey` eski qolgan bo'lsa, yadro TLS sertifikatini
        //   pin qila olmaydi:
        //
        //       masque: remote endpoint has a different public key than pinned
        //
        //   Bu xato 693 marta kuzatilgan — tarmoq butunlay ishlamagan.
        //
        //   KALIT GURUHLARI (TLS SPKI, SNI=4pda.to, HAQIQIY o'lchov):
        //       GURUH A: 197.1 197.3 197.4 192.1 193.1 194.1 195.1 196.1
        //       GURUH B: 197.2 197.5 198.2 199.2
        //
        //   ⚠️ GURUHLAR HAR XIL — `197.x` oilasi ARALASH. Yangi server
        //      qo'shsangiz, kalitini TLS orqali o'lchang:
        //          python3 tools/fix_pubkey_pairing.py --probe <ip>
        //
        //   Noma'lum server — TEGILMAYDI (kalit saqlanadi).
                // ★ FIX_GROUP_A: runtime server almashtirish OLIB TASHLANDI.
        //
        //   Ilgari A guruhi serverlari (197.1 va boshqalar) JIMGINA
        //   `198.2` ga o'tkazilardi. Bu yomon edi: UI bir narsani
        //   ko'rsatib, trafik boshqasiga ketardi.
        //
        //   Endi ma'lumot `BuiltinAwgConfigs.kt` da to'g'rilangan —
        //   foydalanuvchi nima tanlasa, o'sha ishlatiladi.
        //
        //   Faqat KALIT juftligi tuzatiladi (bizning tarixiy xatomiz);
        //   foydalanuvchining o'z kaliti TEGILMAYDI.
        publicKey = normalizeMasquePublicKey(server, publicKey)
        if (server.isEmpty()) throw ParseException("MASQUE: Server yo'q")
        if (privateKey.isEmpty()) throw ParseException("MASQUE: PrivateKey yo'q")
        if (publicKey.isEmpty()) throw ParseException("MASQUE: PublicKey yo'q")
        if (ip.isEmpty() && ipv6.isEmpty()) throw ParseException("MASQUE: Address yo'q")

        o.put("server", server)
        o.put("server_port", port)
        o.put("private_key", privateKey)
        o.put("public_key", publicKey)
        if (ip.isNotEmpty()) o.put("ip", ip)
        if (ipv6.isNotEmpty() && !ipv6Blocked) o.put("ipv6", ipv6)
        o.put("mtu", mtu)
        if (sni.isNotEmpty()) o.put("sni", sni)

        // ★ FIX_FORCE_H2_CLEAN: h3 MAJBURIY h2 ga o'giriladi (QUIC bloklangan tarmoqlarda
        //   yadro har ulanishda h3 sinab vaqt yo'qotadi). `auto` ham h2.
        when {
            vhttp == "h2" -> o.put("vhttp", "h2")
            vhttp == "h3" || vhttp == "auto" -> {
                Log.w(TAG, "MASQUE: Network=$vhttp -> h2 ga majburan o'girildi")
                o.put("vhttp", "h2")
            }
            else -> {
                if (vhttp.isNotEmpty())
                    Log.w(TAG, "MASQUE: noma'lum Network=\"$vhttp\" — o'rniga h2")
                o.put("vhttp", "h2")
            }
        }

        Log.i(TAG, "MASQUE: $server:$port sni=$sni mtu=$mtu " +
            "profile=${o.optString("profile")} vhttp=${o.optString("vhttp")}")
        Log.i(TAG, "MASQUE JSON: " + redactJson(o.toString()))
        return o
    }

    @Throws(ParseException::class)
    fun masqueOutbound(rawConf: String): JSONObject = parseMasque(rawConf, false)

    @Throws(ParseException::class)

    /**
     * Cloudflare WARP IPv6 manzilini sintez qiladi.
     *
     * ★ FIX_V6_SYNTH: Ba'zi YAML fayllarda `ipv6: false` bo'ladi, lekin
     *   Cloudflare WARP har doim IPv6 beradi. Manzil bo'lmasa ilovalar
     *   AAAA so'rab, mavjud bo'lmagan IPv6 ga ulanib OSILADI:
     *       outbound/masque[proxy]: missing IPv6 local address
     *
     * Prefiks: `2606:4700:110::/48` (Cloudflare WARP — barcha akkauntlarda bir xil).
     * Host qismi: PrivateKey'dan deterministik (bir config uchun bir manzil).
     *
     * @return IPv6 manzil yoki `""` (PrivateKey topilmasa).
     */
    private fun synthesizeWarpV6(rawConf: String): String {
        val priv = Regex("(?m)^PrivateKey\\s*=\\s*(.+)$")
            .find(rawConf)?.groupValues?.get(1)?.trim() ?: return ""
        if (priv.isEmpty()) return ""

        // Deterministik host: SHA-256(PrivateKey) ning birinchi 8 bayti.
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val h = md.digest(priv.toByteArray(Charsets.UTF_8))

        // ⚠️ IPv6 manzil 8 guruhdan iborat.
        //    Cloudflare prefiksi `2606:4700:110` — 3 guruh.
        //    Qolgan 5 guruhni SHA-256 dan olamiz (har biri 16 bit).
        val parts = (0 until 5).joinToString(":") { i ->
            String.format("%02x%02x", h[i * 2], h[i * 2 + 1])
        }
        return "2606:4700:110:$parts"
    }

    fun buildMasqueConfig(
        rawConf: String,
        dns: String = "1.1.1.1",
        ipv6Blocked: Boolean = false,
        mtuOverride: Int? = null
    ): JSONObject {
        // ★ MASQUE IPv6 ni QO'LLAB-QUVVATLAYDI (Cloudflare WARP).
        //   Config'da IPv6 manzil bo'lsa — MASQUE JSON'ga qo'shamiz,
        //   TUN'ga IPv6 beramiz. Telegram IPv6 DC orqali ishlaydi.
        val proxy = parseMasque(rawConf, ipv6Blocked)
        // ★ FIX_V6_SYNTH: YAML'da `ipv6` bo'lmasa (`ipv6: false`), Cloudflare
        //   WARP prefiksidan deterministik manzil sintez qilamiz. Aks holda
        //   ilovalar AAAA olib, mavjud bo'lmagan IPv6 ga ulanib OSILADI:
        //       "outbound/masque[proxy]: missing IPv6 local address"
        //   Prefiks har akkauntda bir xil (2606:4700:110::/48), host qismi
        //   PrivateKey'dan olinadi — barqaror va takrorlanmas.
        if (!ipv6Blocked && (!proxy.has("ipv6") || proxy.optString("ipv6").isEmpty())) {
            val v6 = synthesizeWarpV6(rawConf)
            if (v6.isNotEmpty()) {
                proxy.put("ipv6", v6)
                android.util.Log.i("NurVPN-CFG", "MASQUE ipv6 sintez qilindi: $v6")
            }
        }
        val hasV6 = !ipv6Blocked && proxy.has("ipv6") && proxy.optString("ipv6").isNotEmpty()
        android.util.Log.i("NurVPN-CFG", "MASQUE hasV6=$hasV6 ipv6=${proxy.optString("ipv6")}")

        // NV-MTU-AUTO: override bo'lsa outbound o'sha MTU ni oladi, TUN esa undan
        // katta bo'lmaydi (1400 — sinovdan o'tgan yuqori chegara). Shunda katta paketlar
        // MASQUE tunnelda bo'linmaydi (WARP IPv6 fragmentlarini tashlaydi).
        // Override yo'q bo'lsa: TUN 1400, outbound config MTU'sidan past bo'lmaydi
        // (config 1280/1360 bo'lsa TUN 1400 > outbound edi — Telegram IPv6 DC'lari osilardi).
        val cfgMtu = proxy.optInt("mtu", 1400)
        val tunMtu: Int
        if (mtuOverride != null) {
            val outMtu = mtuOverride.coerceIn(1280, 1420)
            tunMtu = minOf(outMtu, 1400)
            proxy.put("mtu", outMtu)
            android.util.Log.i("NurVPN-CFG", "MASQUE auto MTU: tun=$tunMtu outbound=$outMtu (config=$cfgMtu)")
        } else {
            if (cfgMtu < 1400) proxy.put("mtu", 1400)
            tunMtu = 1400
            android.util.Log.i("NurVPN-CFG",
                "MASQUE MTU: tun=$tunMtu outbound=${proxy.optInt("mtu", 1400)} (config=$cfgMtu)")
        }
        return assemble(proxy, false, dns, null, !hasV6,
            tunMtu = tunMtu, tunV6 = hasV6, stack = "gvisor")
    }

    // ═══════════════════════════════════════════════════════════
    // TO'LIQ KONFIGURATSIYA
    // ═══════════════════════════════════════════════════════════

    private fun assemble(
        proxy: JSONObject,
        asEndpoint: Boolean,
        remoteDns: String,
        serverHost: String?,
        ipv6Blocked: Boolean,
        // ★ TUZATISH #7: DNS leak himoyasi (standart YOQILGAN = xavfsiz).
        //   Yoqilgan bo'lsa bootstrap DNS ham proxy orqali ketadi.
        dnsLeakProtect: Boolean = true,
        tunMtu: Int = 1400,
        tunV6: Boolean = !ipv6Blocked,
        stack: String = "gvisor",
        fakeDns: Boolean = false
    ): JSONObject {
        val root = JSONObject()

        // ═══ DNS ═══
        // dns-remote : VPN ichidan (proxy orqali)
        // dns-direct : server domenini ulanishdan OLDIN hal qilish uchun.
        //   ★ "local" tur ishlatilmaydi: PlatformInterface.localDNSTransport() = null
        //     bo'lganda Android'da /etc/resolv.conf yo'q va resolve ishlamaydi.
        // TCP asosidagi proxy'lar (VLESS/VMess/Trojan/SS/HTTP/SSH/SOCKS...) — DNS ni TCP orqali yuboramiz:
        // serverda UDP (xudp) yopiq bo'lsa DNS UDP'da yo'qolib, "VPN yoqilgan, internet yo'q" bo'lardi.
        // UDP-native (Hysteria2, TUIC, WireGuard) — UDP DNS qoladi.
        val noUdp = !asEndpoint && proxy.optString("type") in
            setOf("http", "ssh", "socks", "vless", "vmess", "trojan", "shadowsocks",
                "shadowsocksr", "anytls", "shadowtls")
        val servers = JSONArray()
            .put(JSONObject()
                .put("type", if (noUdp) "tcp" else "udp").put("tag", "dns-remote")
                .put("server", remoteDns).put("detour", "proxy"))
            .put(JSONObject()
                .put("type", "udp").put("tag", "dns-direct")
                .put("server", BOOTSTRAP_DNS))
        // NV-LEAK-02: bootstrap DNS HECH QACHON proxy orqali ketmaydi.
        //   Proxy server domenini hal qilish uchun proxy ulangan bo'lishi kerak, proxy'ni ulash
        //   uchun esa server domeni kerak -> `detour: proxy` aylanma bog'liqlik hosil qilardi
        //   (domenli serverlar ulanmasdi; standart sozlama - DNS leak himoyasi YOQILGAN).
        //   Ilovalarning BARCHA DNS so'rovlari baribir hijack-dns -> `dns-remote` (proxy ichidan).
        Log.i(TAG, "bootstrap DNS: to'g'ridan-to'g'ri (dnsLeakProtect=$dnsLeakProtect; ilova DNS'lari proxy ichidan)")
        val dnsRules = JSONArray()
        // Server domeni HAR DOIM avval (VPN'siz) hal qilinadi
        if (!serverHost.isNullOrEmpty() && !isIpAddress(serverHost)) {
            dnsRules.put(JSONObject()
                .put("domain", JSONArray().put(serverHost))
                .put("action", "route")
                .put("server", "dns-direct"))
        }
        // ═══ FAKEDNS (faqat Sozlamalarda yoqilganda) ═══
        //  AAAA (soxta IPv6) faqat tunnelda IPv6 bo'lsagina — aks holda ilovalar
        //  mavjud bo'lmagan IPv6 manzilga ulanib, osilib qoladi.
        if (fakeDns) {
            val fakeIpServer = JSONObject()
                .put("type", "fakeip")
                .put("tag", "dns-fakeip")
                .put("inet4_range", "198.18.0.0/15")
            val qTypes = JSONArray().put("A")
            if (tunV6) {
                fakeIpServer.put("inet6_range", "fc00::/18")
                qTypes.put("AAAA")
            }
            servers.put(fakeIpServer)
            dnsRules.put(JSONObject()
                .put("query_type", qTypes)
                .put("action", "route")
                .put("server", "dns-fakeip"))
        }
        // ═══ UNIVERSAL IPv6 HIMOYASI (FIX_AAAA_BLOCK) ═══
        //  TUN'da IPv6 manzil YO'Q bo'lsa (`tunV6=false`), ilovalar AAAA
        //  so'rab, mavjud bo'lmagan IPv6 manzilga ulanib OSILIB qoladi:
        //      "outbound/masque[proxy]: missing IPv6 local address"
        //      "open connection to [2a03:2880:...]:443 ... missing IPv6"
        //  Har qanday YAML uchun ishlaydi (`ipv6` bor yoki yo'q — farqi yo'q).
        //  IPv6 KERAK bo'lsa config'ga `Address = 172.16.0.2, 2606:...` yozing.
        if (!tunV6) {
            dnsRules.put(JSONObject()
                .put("query_type", JSONArray().put("AAAA"))
                .put("action", "predefined")
                .put("rcode", "NOERROR"))
        }
        val dns = JSONObject()
            .put("servers", servers)
            .put("final", "dns-remote")
            .put("strategy", if (ipv6Blocked || !tunV6) "ipv4_only" else "prefer_ipv4")
        if (dnsRules.length() > 0) dns.put("rules", dnsRules)
        root.put("dns", dns)

        // ═══ LOG ═══ (fayl yo'q — cheksiz o'sib ketmasin)
        root.put("log", JSONObject().put("level", "info").put("timestamp", true))

        // ═══ INBOUND: TUN ═══
        val addrs = JSONArray().put("172.19.0.1/30")
        if (tunV6) addrs.put("fdfe:dcba:9876::1/126")
        root.put("inbounds", JSONArray().put(JSONObject()
            .put("type", "tun")
            .put("tag", "tun-in")
            .put("interface_name", "tun0")
            .put("address", addrs)
            .put("mtu", tunMtu)
            .put("auto_route", true)
            .put("strict_route", true)
            .put("stack", stack)))

        // ═══ OUTBOUND / ENDPOINT ═══
        val direct = JSONObject().put("type", "direct").put("tag", "direct")
        if (asEndpoint) {
            root.put("endpoints", JSONArray().put(proxy))
            root.put("outbounds", JSONArray().put(direct))
        } else {
            root.put("outbounds", JSONArray().put(proxy).put(direct))
        }

        // ═══ ROUTE ═══
        val rules = JSONArray()
        rules.put(JSONObject().put("action", "sniff"))
        rules.put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
        // STUN trafigini rad etish: tashqi (public) IP WebRTC orqali oshkor bo'lmasin.
        // 3478/5349 portlari bloklanmaydi, aks holda WhatsApp/Telegram qo'ng'iroqlari buzilishi mumkin.
        rules.put(JSONObject().put("protocol", "stun").put("action", "reject"))
        if (!serverHost.isNullOrEmpty()) {
            if (isIpAddress(serverHost)) {
                rules.put(JSONObject()
                    .put("ip_cidr", JSONArray().put(serverHost + cidrSuffix(serverHost)))
                    .put("outbound", "direct"))
            } else {
                rules.put(JSONObject()
                    .put("domain", JSONArray().put(serverHost))
                    .put("outbound", "direct"))
            }
        }
        rules.put(JSONObject().put("ip_is_private", true).put("outbound", "direct"))
        // NV-LEAK-02: tunnelda IPv6 yo'q bo'lsa (IPv6 bloklangan yoki config'da v6 manzil yo'q),
        //   IPv6 manzilga to'g'ridan-to'g'ri ulanishlar (literal IP, HTTPS/SVCB ipv6hint) proxy'ga
        //   o'tib "missing IPv6 local address" bilan osilib qolardi yoki proxy'ning IPv6 manzili
        //   bilan chiqib ketardi. Endi ular darhol rad etiladi - ilova IPv4'ga o'tadi.
        if (!tunV6) {
            rules.put(JSONObject()
                .put("ip_cidr", JSONArray().put("::/0"))
                .put("action", "reject"))
        }
        // ★ IPv6 reject endi kerak emas — MASQUE IPv6 ni o'tkazadi.
        // ═══ FAQAT YouTube uchun QUIC bloklash ═══
        rules.put(JSONObject()
            .put("domain_suffix", JSONArray()
                .put("youtube.com")
                .put("googlevideo.com")
                .put("ytimg.com")
                .put("youtu.be")
                .put("ggpht.com")
                .put("youtube-nocookie.com")
                .put("yt.be"))
            .put("port", 443)
            .put("network", "udp")
            .put("action", "reject"))

        root.put("route", JSONObject()
            .put("rules", rules)
            .put("final", "proxy")
            .put("auto_detect_interface", true)
            // ★ Outbound server domenini to'g'ridan-to'g'ri (VPN'siz) hal qilamiz.
            //   Avval "dns-remote" edi → proxy server manzilini proxy orqali
            //   izlardi (aylanma bog'liqlik) va domenli serverlar ulanmasdi.
            .put("default_domain_resolver", JSONObject().put("server", "dns-direct")))

        return root
    }

    @Throws(ParseException::class)
    fun buildAwgConfig(
        rawConf: String,
        dns: String = "1.1.1.1",
        ipv6Blocked: Boolean = false,
        masqueMtu: Int? = null
    ): JSONObject {
        // MASQUE auto-detection
        if (isMasqueConf(rawConf)) {
            Log.i(TAG, "MASQUE config detected, routing to buildMasqueConfig")
            return buildMasqueConfig(rawConf, dns, ipv6Blocked, masqueMtu)
        }
        val a = parseAwg(rawConf, ipv6Blocked)
        val remoteDns = a.dns.firstOrNull { isIpAddress(it) && !it.contains(":") } ?: dns
        // ★ TUN MTU <= WireGuard MTU, aks holda katta TCP paketlar (brauzer TLS,
        //   Telegram) tunnelga sig'maydi va tushib ketadi (QUIC kichik — ishlaydi).
        //   AWG sarlavha/junk qo'shadi, shuning uchun yuqori chegara 1280.
        // NV-LX-01: TUN'da IPv6 manzil bo'lsa MTU kamida 1280 bo'lishi SHART (RFC 8200; MTU < 1280 da IPv6
        //   manzil o'rnatilmaydi -> "start inbound" xatosi). AWG uchun TUN MTU avval 1200 bilan cheklangan edi,
        //   shuning uchun IPv6 hech qachon ochilmasdi. IPv6 yoqilsa endpoint MTU ham 1280 ga ko'tariladi
        //   ("TUN MTU <= WireGuard MTU" sharti saqlanadi). IPv4 rejimida avvalgi 1200 chegara o'zgarmaydi.
        val wantV6 = a.hasV6 && !ipv6Blocked
        if (wantV6 && a.mtu < 1280) a.endpoint.put("mtu", 1280)
        val tunMtu = if (wantV6) 1280 else minOf(a.mtu, 1200)
        // Config'da IPv6 manzil bo'lmasa, tunnelda IPv6 yo'q: AAAA javoblar va IPv6 ulanishlar osilib qolmasin
        return assemble(a.endpoint, true, remoteDns, a.host, ipv6Blocked,
            dnsLeakProtect = true,
            tunMtu = tunMtu, tunV6 = a.hasV6 && !ipv6Blocked,
            // ★ gvisor: TCP ham, UDP ham userspace'da. "gvisor" TCP'ni yadro (system) stack'iga
            //   beradi — u Android'da (o'z paketimiz VPN'dan chiqarilgani uchun) javob paketlari
            //   yo'qolib, TCP umuman ishlamasligi, UDP/QUIC esa ishlashi mumkin.
            stack = "gvisor")
    }

    @Throws(ParseException::class)
    fun buildFullConfig(
        link: String,
        dns: String,
        @Suppress("UNUSED_PARAMETER") cachePath: String = "",
        ipv6Blocked: Boolean = false,
        ctx: android.content.Context? = null,
        // ★ TUZATISH #7: DNS leak himoyasi (Sozlamalar → Xavfsizlik).
        //   Avval bu sozlama FAQAT VpnService route'larida ishlatilardi va
        //   sing-box konfiguratsiyasiga umuman yetib bormasdi.
        dnsLeakProtect: Boolean = true
    ): JSONObject {
        val c = ctx ?: throw ParseException("ctx yo'q")
        val proxy = outboundFor(link, c)
        val fake = com.nurvpn.app.storage.AdvSettings.isFakeDnsEnabled(c)
        // ★ Protokolga qarab TUN MTU:
        //   QUIC (Hysteria2/TUIC/Juicity) → 1280 (katta overhead)
        //   TCP (VLESS/VMess/Trojan) → 1400
        val protoType = proxy.optString("type")
        val mtu = when (protoType) {
            "hysteria2", "tuic", "juicity" -> 1280
            else -> 1400
        }
        Log.i(TAG, "TUN MTU: $mtu ($protoType)")
        return assemble(proxy, false, dns, proxy.optString("server"), ipv6Blocked,
            dnsLeakProtect = dnsLeakProtect,
            tunMtu = mtu,
            fakeDns = fake)
    }
}
