package com.nurvpn.app.util

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.nurvpn.app.config.SingBoxConfig
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.NetworkInterface as BoxNetworkInterface
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import org.json.JSONArray
import java.io.File

/**
 * NV-AI-REAL: "AI AWG / AI MASQUE" uchun HAQIQIY yuklama testi.
 *
 * Ping (TCP/ICMP) serverning o'ziga yetib borishini o'lchaydi, VPN tunnel ichidan chiqishni emas.
 * Bu esa sing-box'ning o'z `URLTestOutbound` (lx CommandClient) funksiyasi orqali har bir config
 * uchun real HTTP so'rov yuborib, tunnel ichidagi kechikishni o'lchaydi.
 *
 * Har bir config uchun vaqtinchalik (TUN'siz) sing-box nusxasi alohida `aitest/` papkasida ko'tariladi.
 * VPN xizmati ishlab turgan bo'lsa `Libbox.setup` global yo'llarni almashtirib xizmatga zarar beradi —
 * shuning uchun chaqiruvchi avval xizmatni to'xtatib, keyin chaqiradi.
 */
object RealLoadTester {

    private const val TAG = "NurVPN-AI"

    /** Bitta URL probe uchun maksimal kutish (ms). AWG qo'l siqishi sekin bo'lishi mumkin. */
    private const val PROBE_TIMEOUT_MS = 6000

    /** Bitta config uchun ikki bosqichga jami byudjet (ms). */
    private const val CONFIG_BUDGET_MS = 13000

    /**
     * IKKI BOSQICHLI test — config faqat IKKALASIDAN o'tsa "ishlaydi" hisoblanadi.
     *
     * 1-bosqich (tunnel): IP manzilli probe — DNS'ga bog'liq emas, tunnel ichidan TCP chiqishni isbotlaydi.
     * 2-bosqich (real): haqiqiy domenli probe — DNS + TLS bilan chinakam internetni isbotlaydi.
     *
     * Ilgari bitta muvaffaqiyatli URL yetarli edi va 5s timeout ko'p config'larni noto'g'ri rad etardi.
     */
    // Bitta IP probe yetarli: ikkinchi URL har bir ishlamagan config uchun
    // qo'shimcha 8s sarflaydi va AI testini cho'zadi (1.1.1.1 yetib boradi).
    private val STAGE_TUNNEL_URLS = arrayOf(
        "http://1.1.1.1/"
    )
    private val STAGE_REAL_URLS = arrayOf(
        "https://www.gstatic.com/generate_204",
        "http://cp.cloudflare.com/generate_204"
    )

    /** URLTestOutbound shartnomasi: delay faqat error bo'sh bo'lganda haqiqiy (0 ms ham muvaffaqiyat). */
    fun isProbeSuccess(error: String?, delayMs: Int): Boolean =
        error.isNullOrEmpty() && delayMs >= 0

    /** IKKALA bosqich ham o'tgan configgina ulanishga loyiq. */
    fun isConfigEligible(tunnelDelay: Int, realDelay: Int): Boolean =
        tunnelDelay >= 0 && realDelay >= 0

    /** Foiz: done/total, 0..100 oralig'ida. */
    fun progressPercent(done: Int, total: Int): Int =
        if (total <= 0) 0 else done.coerceIn(0, total) * 100 / total

    /** Eng kichik kechikishli muvaffaqiyatli config indeksi; hech biri ishlamasa -1. */
    fun pickBest(delays: IntArray?): Int {
        if (delays == null) return -1
        var best = -1
        for (i in delays.indices) {
            if (delays[i] >= 0 && (best < 0 || delays[i] < delays[best])) best = i
        }
        return best
    }

    /**
     * @param rawConfs configlarning raw matni (null - o'tkazib yuboriladi)
     * @param onProgress har bir config tekshirilgach (done, total); fon oqimida chaqiriladi
     * @param cancelled true qaytarsa test to'xtatiladi (masalan, foydalanuvchi VPN'ni yoqdi)
     * @param buildConfig config JSON'ini quradi; null bo'lsa AWG/MASQUE (`buildAwgConfig`).
     *                    Xray linklar uchun `buildFullConfig` uzatiladi.
     * @return har bir config uchun kechikish (ms) yoki -1; hech biri ishlamasa yoki bekor qilinsa null
     */
    fun measure(
        context: Context,
        rawConfs: List<String?>,
        dns: String,
        ipv6Blocked: Boolean,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
        buildConfig: ((String) -> org.json.JSONObject)? = null,
        // Umumiy vaqt byudjeti: tugasa, qolgan configlar tekshirilmaydi (natija saqlanadi).
        totalBudgetMs: Long = 0L,
        // Nechta config o'tgach to'xtash (0 = hammasini tekshirish). Tez ulash uchun 1.
        stopAfterSuccess: Int = 0
    ): IntArray? {
        if (rawConfs.isEmpty()) return null
        val out = IntArray(rawConfs.size) { -1 }
        val total = rawConfs.size
        var anyOk = false
        var aborted = false
        var passed = 0
        val startedAt = SystemClock.elapsedRealtime()
        val totalDeadline = if (totalBudgetMs > 0) startedAt + totalBudgetMs else Long.MAX_VALUE
        onProgress(0, total)
        val testDir = File(context.filesDir, "aitest")
        val work = File(testDir, "work")
        try {
            // Alohida basePath: xizmatning filesDir/command.sock fayliga umuman tegmaymiz
            testDir.deleteRecursively()
            work.mkdirs()
            val setup = SetupOptions()
            setup.basePath = testDir.absolutePath
            setup.workingPath = work.absolutePath
            setup.tempPath = work.absolutePath
            setup.fixAndroidStack = true
            setup.debug = false
            Libbox.setup(setup)
        } catch (t: Throwable) {
            Log.w(TAG, "AI real setup xato: ${t.message}")
            runCatching { testDir.deleteRecursively() }
            return null
        }
        val platform = TestPlatform(context.applicationContext)
        val srv = try {
            Libbox.newCommandServer(SERVER_HANDLER, platform)
        } catch (t: Throwable) {
            Log.w(TAG, "AI real server xato: ${t.message}")
            runCatching { testDir.deleteRecursively() }
            return null
        }
        try {
            srv.start()
            val client = Libbox.newStandaloneCommandClient()
            for (i in rawConfs.indices) {
                if (cancelled()) {
                    aborted = true
                    break
                }
                if (SystemClock.elapsedRealtime() >= totalDeadline) break
                val raw = rawConfs[i]
                val delay = if (raw == null) -1 else try {
                    testOne(srv, client, raw, dns, ipv6Blocked, buildConfig)
                } catch (t: Throwable) {
                    Log.w(TAG, "AI real test xato: ${t.message}")
                    -1
                }
                out[i] = delay
                if (delay >= 0) {
                    anyOk = true
                    passed++
                }
                onProgress(i + 1, total)
                if (stopAfterSuccess > 0 && passed >= stopAfterSuccess) break
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AI real server xato: ${t.message}")
            aborted = true
        } finally {
            runCatching { srv.closeService() }
            runCatching { srv.close() }
            runCatching { platform.release() }
            runCatching { testDir.deleteRecursively() }
        }
        return if (!aborted && anyOk) out else null
    }

    /** Bitta config uchun vaqtinchalik yadro ko'tarib, ikkala bosqichdan o'tkazib kechikishni o'lchaydi. */
    private fun testOne(
        srv: CommandServer,
        client: CommandClient,
        raw: String,
        dns: String,
        ipv6Blocked: Boolean,
        buildConfig: ((String) -> org.json.JSONObject)? = null
    ): Int {
        val cfg = buildConfig?.invoke(raw)
            ?: SingBoxConfig.buildAwgConfig(raw, dns, ipv6Blocked, null)
        // Test uchun TUN kerak emas: faqat outbound/endpoint orqali dial qilinadi
        cfg.put("inbounds", JSONArray())
        cfg.optJSONObject("route")?.put("auto_detect_interface", false)
        srv.startOrReloadService(cfg.toString(), OverrideOptions())

        val deadline = SystemClock.elapsedRealtime() + CONFIG_BUDGET_MS
        // IKKI BOSQICHLI: avval DNSsiz tunnel, keyin haqiqiy domenli internet tekshiriladi.
        val tunnelDelay = probeStage(client, STAGE_TUNNEL_URLS, deadline)
        if (tunnelDelay < 0) {
            Log.w(TAG, "AI real: 1-bosqich (tunnel) o'tmadi")
            return -1
        }
        val realDelay = probeStage(client, STAGE_REAL_URLS, deadline)
        if (realDelay < 0) {
            Log.w(TAG, "AI real: 2-bosqich (real) o'tmadi")
            return -1
        }
        if (!isConfigEligible(tunnelDelay, realDelay)) return -1
        Log.w(TAG, "AI real: OK tunnel=${tunnelDelay}ms real=${realDelay}ms")
        return minOf(tunnelDelay, realDelay)
    }

    /** Bitta bosqich: URL'lar navbat bilan sinaladi, birinchi muvaffaqiyatlisi qaytadi; aks holda -1. */
    private fun probeStage(client: CommandClient, urls: Array<String>, deadline: Long): Int {
        for (url in urls) {
            val left = (deadline - SystemClock.elapsedRealtime()).toInt()
            if (left < 500) break
            val timeout = minOf(PROBE_TIMEOUT_MS, left)
            val r = try {
                client.urlTestOutbound("proxy", url, timeout)
            } catch (t: Throwable) {
                Log.i(TAG, "AI real probe xato: ${t.message} ($url)")
                continue
            }
            if (isProbeSuccess(r.error, r.delay)) {
                Log.w(TAG, "AI real: ${r.delay}ms ($url)")
                return r.delay
            }
            Log.w(TAG, "AI real: xato=${r.error} delay=${r.delay} ($url)")
        }
        return -1
    }

    private val SERVER_HANDLER = object : CommandServerHandler {
        override fun connectSSHAgent(): Int = -1
        override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
        override fun serviceReload() {}
        override fun serviceStop() {}
        override fun setSystemProxyEnabled(isEnabled: Boolean) {}
        override fun triggerNativeCrash() {}
        override fun writeDebugMessage(message: String) {}
    }

    /**
     * Test platform: TUN/inbound yo'q, lekin Android'ning haqiqiy interfeyslari va
     * default-interface monitor'i beriladi. Aks holda sing-box "missing default interface"
     * deb tarmoqni pause qiladi va WireGuard/AWG endpoint'i ishlamaydi.
     */
    private class TestPlatform(private val ctx: Context) : PlatformInterface {
        private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
            as android.net.ConnectivityManager
        private val callbacks = java.util.concurrent.ConcurrentHashMap<
            InterfaceUpdateListener, android.net.ConnectivityManager.NetworkCallback>()

        private fun isTunOrVpn(name: String, caps: android.net.NetworkCapabilities?): Boolean =
            name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("ipsec") ||
                (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true)

        private fun pushDefault(l: InterfaceUpdateListener) {
            try {
                var bestName: String? = null
                var bestIdx = 0
                var bestMetered = false
                for (n in cm.allNetworks) {
                    val lp = cm.getLinkProperties(n) ?: continue
                    val name = lp.interfaceName ?: continue
                    val caps = cm.getNetworkCapabilities(n) ?: continue
                    if (isTunOrVpn(name, caps)) continue
                    if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                    bestName = name
                    bestIdx = java.net.NetworkInterface.getByName(name)?.index ?: 0
                    bestMetered = !caps.hasCapability(
                        android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    if (caps.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) break
                }
                if (!bestName.isNullOrEmpty()) {
                    l.updateDefaultInterface(bestName, bestIdx, bestMetered, false)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "TEST default iface xato: ${t.message}")
            }
        }

        override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
            if (listener == null) return
            try {
                pushDefault(listener)
                val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) { pushDefault(listener) }
                    override fun onLost(network: android.net.Network) { pushDefault(listener) }
                    override fun onLinkPropertiesChanged(
                        network: android.net.Network, lp: android.net.LinkProperties
                    ) { pushDefault(listener) }
                }
                val req = android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                callbacks.put(listener, cb)?.let { runCatching { cm.unregisterNetworkCallback(it) } }
                cm.registerNetworkCallback(req, cb)
            } catch (t: Throwable) {
                Log.w(TAG, "TEST monitor start xato: ${t.message}")
            }
        }

        override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
            val cb = callbacks.remove(listener) ?: return
            runCatching { cm.unregisterNetworkCallback(cb) }
        }

        fun release() {
            for (cb in callbacks.values) runCatching { cm.unregisterNetworkCallback(cb) }
            callbacks.clear()
        }

        override fun getInterfaces(): NetworkInterfaceIterator {
            val list = ArrayList<BoxNetworkInterface>()
            try {
                for (jni in java.util.Collections.list(
                        java.net.NetworkInterface.getNetworkInterfaces())) {
                    try {
                        if (jni.isLoopback || !jni.isUp) continue
                        val ni = BoxNetworkInterface()
                        ni.setName(jni.name)
                        ni.setIndex(jni.index)
                        ni.setMTU(if (jni.mtu > 0) jni.mtu else 1500)
                        var flags = 0x1
                        if (jni.supportsMulticast()) flags = flags or 0x1000
                        ni.setFlags(flags)
                        val addrs = ArrayList<String>()
                        for (ifa in jni.interfaceAddresses) {
                            val ia = ifa.address ?: continue
                            val ha = ia.hostAddress ?: continue
                            addrs.add("${ha.substringBefore("%")}/${ifa.networkPrefixLength.toInt()}")
                        }
                        ni.setAddresses(stringIter(addrs))
                        ni.setDNSServer(stringIter(emptyList()))
                        ni.setMetered(false)
                        ni.setType(when {
                            jni.name.startsWith("wlan") -> 0
                            jni.name.startsWith("rmnet") ||
                                jni.name.startsWith("ccmni") ||
                                jni.name.startsWith("pdp") -> 1
                            jni.name.startsWith("eth") -> 2
                            else -> 3
                        })
                        list.add(ni)
                    } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                Log.w(TAG, "TEST interfaces xato: ${t.message}")
            }
            return object : NetworkInterfaceIterator {
                private var i = 0
                override fun hasNext(): Boolean = i < list.size
                override fun next(): BoxNetworkInterface = list[i++]
            }
        }

        private fun stringIter(list: List<String>) = object : StringIterator {
            private var i = 0
            override fun hasNext(): Boolean = i < list.size
            override fun next(): String = list[i++]
            override fun len(): Int = list.size
        }

        override fun autoDetectInterfaceControl(fd: Int) {}
        override fun cancelNotification(key: String, id: Int) {}
        override fun checkPlatformShell() {}
        override fun clearDNSCache() {}
        override fun closeNeighborMonitor(listener: NeighborUpdateListener) {}
        override fun createBridge(options: BridgeOptions): BridgeSession? = null
        override fun findConnectionOwner(
            ipProtocol: Int, sourceAddress: String, sourcePort: Int,
            destinationAddress: String, destinationPort: Int
        ): ConnectionOwner? = null
        override fun includeAllNetworks(): Boolean = false
        override fun localDNSTransport(): LocalDNSTransport? = null
        override fun lookupSFTPServer(): String? = null
        override fun lookupUser(username: String): PlatformUser? = null
        override fun openShellSession(
            user: PlatformUser, command: String, environment: StringIterator,
            terminalType: String, columns: Int, rows: Int
        ): ShellSession? = null
        override fun openTun(options: TunOptions): Int = -1
        override fun readSystemSSHHostKey(): String? = null
        override fun readWIFIState(): WIFIState? = null
        override fun registerMyInterface(name: String) {}
        override fun sendNotification(notification: Notification) {}
        override fun startNeighborMonitor(listener: NeighborUpdateListener) {}
        override fun tailscaleHostname(): String? = null
        override fun underNetworkExtension(): Boolean = false
        override fun usePlatformAutoDetectInterfaceControl(): Boolean = false
        override fun usePlatformBridge(): Boolean = false
        override fun usePlatformShell(): Boolean = false
        override fun useProcFS(): Boolean = false
    }
}
