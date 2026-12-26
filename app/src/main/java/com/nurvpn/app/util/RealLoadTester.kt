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

    /** Bitta URL probe uchun maksimal kutish (ms). */
    private const val PROBE_TIMEOUT_MS = 5000

    /** Bitta config uchun ikkala URL ga jami byudjet (ms). */
    private const val CONFIG_BUDGET_MS = 7000

    /** Bloklanishi mumkin bo'lgan hududlar uchun ikki xil probe. */
    private val TEST_URLS = arrayOf(
        "https://www.gstatic.com/generate_204",
        "http://cp.cloudflare.com/generate_204"
    )

    /** URLTestOutbound shartnomasi: delay faqat error bo'sh bo'lganda haqiqiy (0 ms ham muvaffaqiyat). */
    fun isProbeSuccess(error: String?, delayMs: Int): Boolean =
        error.isNullOrEmpty() && delayMs >= 0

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
     * @return har bir config uchun kechikish (ms) yoki -1; hech biri ishlamasa yoki bekor qilinsa null
     */
    fun measure(
        context: Context,
        rawConfs: List<String?>,
        dns: String,
        ipv6Blocked: Boolean,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false }
    ): IntArray? {
        if (rawConfs.isEmpty()) return null
        val out = IntArray(rawConfs.size) { -1 }
        val total = rawConfs.size
        var anyOk = false
        var aborted = false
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
        val srv = try {
            Libbox.newCommandServer(SERVER_HANDLER, PLATFORM)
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
                val raw = rawConfs[i]
                val delay = if (raw == null) -1 else try {
                    testOne(srv, client, raw, dns, ipv6Blocked)
                } catch (t: Throwable) {
                    Log.w(TAG, "AI real test xato: ${t.message}")
                    -1
                }
                out[i] = delay
                if (delay >= 0) anyOk = true
                onProgress(i + 1, total)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AI real server xato: ${t.message}")
            aborted = true
        } finally {
            runCatching { srv.closeService() }
            runCatching { srv.close() }
            runCatching { testDir.deleteRecursively() }
        }
        return if (!aborted && anyOk) out else null
    }

    /** Bitta config uchun vaqtinchalik yadro ko'tarib, tunnel ichidagi kechikishni o'lchaydi. */
    private fun testOne(
        srv: CommandServer,
        client: CommandClient,
        raw: String,
        dns: String,
        ipv6Blocked: Boolean
    ): Int {
        val cfg = SingBoxConfig.buildAwgConfig(raw, dns, ipv6Blocked, null)
        // Test uchun TUN kerak emas: faqat outbound/endpoint orqali dial qilinadi
        cfg.put("inbounds", JSONArray())
        cfg.optJSONObject("route")?.put("auto_detect_interface", false)
        srv.startOrReloadService(cfg.toString(), OverrideOptions())

        val deadline = SystemClock.elapsedRealtime() + CONFIG_BUDGET_MS
        for (url in TEST_URLS) {
            val left = (deadline - SystemClock.elapsedRealtime()).toInt()
            if (left < 500) break
            val timeout = minOf(PROBE_TIMEOUT_MS, left)
            val t0 = SystemClock.elapsedRealtime()
            val r = try {
                client.urlTestOutbound("proxy", url, timeout)
            } catch (t: Throwable) {
                Log.i(TAG, "AI real probe xato: ${t.message} ($url)")
                continue
            }
            if (isProbeSuccess(r.error, r.delay)) {
                Log.i(TAG, "AI real: ${r.delay}ms ($url)")
                return r.delay
            }
            Log.i(TAG, "AI real: xato=${r.error} delay=${r.delay} ($url)")
            // Timeout bo'lsa ikkinchi URL ham shu configda qotadi — vaqtni tejaymiz.
            if (SystemClock.elapsedRealtime() - t0 >= timeout - 200) break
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

    /** Minimal platform: test configida TUN/inbound yo'q, faqat dialer ishlaydi. */
    private val PLATFORM = object : PlatformInterface {
        override fun autoDetectInterfaceControl(fd: Int) {}
        override fun cancelNotification(key: String, id: Int) {}
        override fun checkPlatformShell() {}
        override fun clearDNSCache() {}
        override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {}
        override fun closeNeighborMonitor(listener: NeighborUpdateListener) {}
        override fun createBridge(options: BridgeOptions): BridgeSession? = null
        override fun findConnectionOwner(
            ipProtocol: Int, sourceAddress: String, sourcePort: Int,
            destinationAddress: String, destinationPort: Int
        ): ConnectionOwner? = null
        override fun getInterfaces(): NetworkInterfaceIterator? = EMPTY_INTERFACES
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
        override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {}
        override fun startNeighborMonitor(listener: NeighborUpdateListener) {}
        override fun tailscaleHostname(): String? = null
        override fun underNetworkExtension(): Boolean = false
        override fun usePlatformAutoDetectInterfaceControl(): Boolean = false
        override fun usePlatformBridge(): Boolean = false
        override fun usePlatformShell(): Boolean = false
        override fun useProcFS(): Boolean = false
    }

    private val EMPTY_INTERFACES = object : NetworkInterfaceIterator {
        override fun hasNext(): Boolean = false
        override fun next(): io.nekohasekai.libbox.NetworkInterface? = null
    }
}
