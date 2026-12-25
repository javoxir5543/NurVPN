package com.nurvpn.app.util

import android.content.Context
import android.util.Log
import com.nurvpn.app.config.SingBoxConfig
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandClient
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
 * Har bir config uchun vaqtinchalik (TUN'siz) sing-box nusxasi ko'tariladi va test tugagach yopiladi.
 * Biror sabab bilan ishlamasa `null` qaytaradi - chaqiruvchi eski ping usuliga qaytadi.
 */
object RealLoadTester {

    private const val TAG = "NurVPN-AI"
    private const val TIMEOUT_MS = 5000

    /** Bloklanishi mumkin bo'lgan hududlar uchun ikki xil probe. */
    private val TEST_URLS = arrayOf(
        "https://www.gstatic.com/generate_204",
        "http://cp.cloudflare.com/generate_204"
    )

    /**
     * @param rawConfs configlarning raw matni (null - o'tkazib yuboriladi)
     * @return har bir config uchun kechikish (ms) yoki -1; hech biri ishlamasa null
     */
    fun measure(
        context: Context,
        rawConfs: List<String?>,
        dns: String,
        ipv6Blocked: Boolean
    ): IntArray? {
        val out = IntArray(rawConfs.size) { -1 }
        var anyOk = false
        val work = File(context.filesDir, "aiwork")
        try {
            work.mkdirs()
            // Eski command socket qolib ketgan bo'lsa, yangi server unga bog'lanmasin
            File(context.filesDir, "command.sock").delete()
            val setup = SetupOptions()
            setup.basePath = context.filesDir.absolutePath
            setup.workingPath = work.absolutePath
            setup.tempPath = work.absolutePath
            setup.fixAndroidStack = true
            setup.debug = false
            Libbox.setup(setup)
        } catch (t: Throwable) {
            Log.w(TAG, "AI real setup xato: ${t.message}")
            return null
        }
        for (i in rawConfs.indices) {
            val raw = rawConfs[i] ?: continue
            val delay = try {
                testOne(raw, dns, ipv6Blocked)
            } catch (t: Throwable) {
                Log.w(TAG, "AI real test xato: ${t.message}")
                -1
            }
            out[i] = delay
            if (delay > 0) anyOk = true
        }
        return if (anyOk) out else null
    }

    /** Bitta config uchun vaqtinchalik yadro ko'tarib, tunnel ichidagi kechikishni o'lchaydi. */
    private fun testOne(raw: String, dns: String, ipv6Blocked: Boolean): Int {
        val cfg = SingBoxConfig.buildAwgConfig(raw, dns, ipv6Blocked, null)
        // Test uchun TUN kerak emas: faqat outbound/endpoint orqali dial qilinadi
        cfg.put("inbounds", JSONArray())
        cfg.optJSONObject("route")?.put("auto_detect_interface", false)
        val json = cfg.toString()

        val srv = Libbox.newCommandServer(SERVER_HANDLER, PLATFORM)
        var client: CommandClient? = null
        try {
            srv.start()
            srv.startOrReloadService(json, OverrideOptions())
            client = Libbox.newStandaloneCommandClient()
            for (url in TEST_URLS) {
                val r = try {
                    client.urlTestOutbound("proxy", url, TIMEOUT_MS)
                } catch (t: Throwable) {
                    Log.i(TAG, "AI real probe xato: ${t.message} ($url)")
                    continue
                }
                if (r.error.isNullOrEmpty() && r.delay > 0) {
                    Log.i(TAG, "AI real: ${r.delay}ms ($url)")
                    return r.delay
                }
                Log.i(TAG, "AI real: xato=${r.error} delay=${r.delay} ($url)")
            }
            return -1
        } finally {
            runCatching { client?.disconnect() }
            runCatching { srv.closeService() }
            runCatching { srv.close() }
        }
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
