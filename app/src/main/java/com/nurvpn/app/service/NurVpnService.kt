package com.nurvpn.app.service
import com.nurvpn.app.R
import com.nurvpn.app.core.SubLimit
import com.nurvpn.app.core.TunnelState
import com.nurvpn.app.util.DNSLeakProtection
import com.nurvpn.app.util.IPv6Blocker
import com.nurvpn.app.storage.SplitTunnelStore
import com.nurvpn.app.service.NurVpnTileService
import com.nurvpn.app.ui.MainActivity
import com.nurvpn.app.config.SingBoxConfig
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState





import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.File
import java.net.NetworkInterface
import java.util.Collections

class NurVpnService : VpnService() {

    companion object {
        const val CH_ID = "vpn"
        const val NOTIF_ID = 1
        const val TAG = "NurVPN-Svc"
        @Volatile private var guardInstalled = false
        @Volatile private var guardService: java.lang.ref.WeakReference<NurVpnService>? = null

        /** Xizmat tirikmi (onCreate .. cleanup tugagan onDestroy). AI real test command.sock to'qnashmasligi uchun. */
        @Volatile @JvmField var isActive = false
    }

    /** Start/Stop bir vaqtda chaqirilishini oldini oladi. */
    @Volatile private var isTransitioning = false

    /** Oxirgi start/stop vaqti (debounce uchun). */
    @Volatile private var lastToggleTime = 0L

    /** Service generation — eski START'ni o'tkazib yuborish uchun. */
    @Volatile private var serviceGeneration = 0L

    /** Pause holati (notification'dan boshqariladi). */
    @Volatile private var isPaused = false

    /** Oxirgi ishlatilgan libbox JSON config (resume uchun). */
    @Volatile private var lastConfigJson: String? = null

    /** Oxirgi connect intent (resume uchun). */
    @Volatile private var lastConnectIntent: Intent? = null

    private var tun: ParcelFileDescriptor? = null
    private var server: CommandServer? = null
    private var underlyingNetwork: android.net.Network? = null

    // ═══════ NETWORK RESTART (WiFi ↔ Cellular) ═══════

    @Volatile private var pendingNetworkRestart = false

    // ═══ RESTART LOOP OLDINI OLISH (KUCHLI) ═══
    @Volatile private var isRestarting = false           // restart ketmoqda
    /** ★ C5: kill-switch bloklovchi TUN faolmi? */
    @Volatile private var blockTun: android.os.ParcelFileDescriptor? = null
    @Volatile private var lastNetworkHandle: Long = 0L   // oxirgi tarmoq
    @Volatile private var lastRestartTime: Long = 0L     // oxirgi restart vaqti

    // ═══════════════════════════════════════════════════════════════════
    //  ★ FIX122-LOOP: BIRINCHI TARMOQ HODISASINI AJRATISH
    //
    //  ILDIZ SABAB (logcat 00:37:10 bilan tasdiqlangan):
    //  VPN birinchi yoqilganda `onAvailable` chaqiriladi va uchta filtr
    //  ham ishlamaydi:
    //     • lastRestartTime = 0 → "cooldown o'tgan" deb hisoblanadi
    //     • lastNetworkHandle = 0 → "boshqa tarmoq" deb hisoblanadi
    //  Natijada VPN HECH QANDAY sababsiz restart qilinadi, restart
    //  paytida TUN o'chib-yonadi va YANA onAvailable → LOOP.
    //
    //  Yechim: birinchi hodisani "joriy tarmoq" sifatida yozib olamiz,
    //  restart FAQAT keyingi haqiqiy tarmoq o'zgarishida bo'ladi.
    // ═══════════════════════════════════════════════════════════════════
    @Volatile private var networkBaselineReady = false
    @Volatile private var lastCapPush = 0L

    // ═══════════════════════════════════════════════════════════════════
    //  ★ FIX123-SYSRESTART: TIZIM TIKLASH BAYROG'I
    //
    //  QURILMADA TASDIQLANDI (00:40:03, 90 sekundlik test):
    //    sing-box started : 16 marta  ← har 5 sekundda qayta!
    //    onStartCommand   : 23 marta, HAMMASI intent = null
    //
    //  `onStartCommand(null)` = Android xizmatni QAYTA TIKLAMOQDA.
    //  Bu holatda ilova VPN ni XOHLAMAYDI — hech narsa ochilmasligi
    //  kerak. Lekin `stopSelf(startId)` YETARLI EMAS: agar shu payt
    //  boshqa (kattaroq) startId bilan START kelgan bo'lsa, xizmat
    //  TO'XTAMAYDI va allaqachon ishga tushgan `runConnect()` thread
    //  `Libbox.setup` + `openTun` ni QAYTA bajaradi → LOOP.
    //
    //  Bu bayroq `runConnect`/`connectLocked` ga "to'xta" deb aytadi.
    // ═══════════════════════════════════════════════════════════════════
    @Volatile private var isSystemRestart = false

    @Volatile private var restartScheduledTime: Long = 0L // rejalashtirilgan vaqt

    // ★ TUZATISH #12 (BUG #3): loop'ni to'xtatish uchun vaqtlar oshirildi.
    //   Avval 5s/3s edi — bu aynan foydalanuvchi ko'rgan 2-3 sekundlik
    //   ON/OFF siklini hosil qilardi.
    private val MIN_RESTART_INTERVAL_MS = 15_000L  // 15 sekund (5s → 15s)
    private val NETWORK_STABILIZE_MS = 8_000L      // 8 sekund (3s → 8s)

    /** ★ TUZATISH #12: ketma-ket xatolar — 3 tadan keyin to'xtaymiz. */
    private val consecutiveFailures = java.util.concurrent.atomic.AtomicInteger(0)
    private val maxConsecutiveFailures = 3
    // NET_PATCH_APPLIED

    private val networkRestartHandler = Handler(Looper.getMainLooper())
    private val networkRestartRunnable = Runnable {
        Thread { try { doNetworkRestart() } catch (t: Throwable) { Log.e(TAG, "doNetworkRestart xatosi", t); isRestarting = false; retryNetworkRestartLater() } }.apply { name = "NurVPN-netrestart" }.start()
    }

    // NV-BATT-02: tarmoq yo'q / hali validated emas bo'lsa avval har 2 s da CHEKSIZ qayta urinish
    // bo'lardi (har safar yangi Thread) - samolyot rejimi yoki aloqasiz joyda CPU'ni uyg'otib turardi.
    // Endi: eksponensial backoff (2, 4, 8, 16, 30, 30 s), 6 urinishdan keyin to'xtaymiz;
    // keyingi urinishni tizimning onAvailable / onCapabilitiesChanged callback'i boshlaydi.
    private val netRetryCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val NET_RETRY_MAX = 6

    private fun retryNetworkRestartLater() {
        isRestarting = false
        val n = netRetryCount.incrementAndGet()
        if (n > NET_RETRY_MAX) {
            pendingNetworkRestart = false
            Log.w(TAG, "network tiklanmadi - $NET_RETRY_MAX urinishdan keyin to'xtadik, callback kutamiz")
            return
        }
        pendingNetworkRestart = true
        val delay = minOf(2000L shl (n - 1), 30_000L)
        Log.i(TAG, "network restart qayta urinish #$n - ${delay}ms dan keyin")
        networkRestartHandler.postDelayed(networkRestartRunnable, delay)
    }

    /**
     * Network switch restart logikasi — alohida funksiya.
     * (Runnable ichida o'ziga murojaat qilish Kotlin'da xato beradi)
     */
    /**
     * ★ TUZATISH #12 (BUG #3): xizmat yaratilganda crash guard o'rnatiladi.
     *
     * ⚠️ Bu metod AVVAL YO'Q edi. Endi qo'shildi — chunki crash
     * oldini olish uchun ilova darajasida ushlagich kerak.
     */
    override fun onCreate() {
        super.onCreate()
        isActive = true
        installCrashGuard()
    }


    /**
     * ★ TUZATISH #12 (BUG #3): crash-oldini-ushlash himoyasi.
     *
     * Agar qandaydir kutilmagan istisno baribir ushlanmasa, bu handler
     * ishga tushadi. U:
     *   1. Xatoni to'liq logga yozadi (stack trace bilan)
     *   2. FAQAT UI oqimi / jiddiy xatoda xizmatni to'xtatadi; fon oqimi xatosi VPN'ni TO'XTATMAYDI (NV-ERR-01)
     *   3. Foydalanuvchiga xabar beradi
     *
     * ⚠️ Bu "yashirish" emas — chunki xato TO'LIQ logga tushadi va
     * foydalanuvchi xabar oladi. Maqsad: loop'ni to'xtatish.
     */
    private fun installCrashGuard() {
        // Servis zaif havola orqali saqlanadi: handler eski servisni xotirada
        // ushlab turmaydi va har onCreate'da zanjirga qayta qo'shilmaydi.
        guardService = java.lang.ref.WeakReference(this)
        if (guardInstalled) return
        guardInstalled = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // NV-ERR-01: jarayonni FAQAT asosiy (UI) oqim yoki jiddiy xato (xotira / stek tugashi) to'xtatadi.
            // Avval HAR QANDAY fon oqimidagi xato (ping, yuklash, ...) xizmatni to'xtatib, jarayonni o'ldirardi:
            // tunnel va kill-switch bloki shu bilan yo'qolib, REAL IP oshkor bo'lardi. Endi fon oqimida xato
            // logga yoziladi va faqat o'sha oqim tugaydi - VPN yashashda davom etadi.
            val fatal = thread === android.os.Looper.getMainLooper().thread ||
                throwable is OutOfMemoryError || throwable is StackOverflowError
            try {
                Log.e(TAG, "USHLANMAGAN ISTISNO (${thread.name}, fatal=$fatal)", throwable)
                com.nurvpn.app.core.LogBuffer.add(
                    "CRASH[${thread.name}]: ${throwable.javaClass.simpleName}: ${throwable.message}")
                if (fatal) {
                    val svc = guardService?.get()
                    try { svc?.stopSelf() } catch (_: Throwable) {}
                    try { svc?.broadcast("error",
                        "Kutilmagan xato: ${throwable.javaClass.simpleName}") } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
                // handler ichida ham crash bo'lmasin
            } finally {
                if (fatal) prev?.uncaughtException(thread, throwable)
            }
        }
        Log.i(TAG, "Crash guard o'rnatildi")
    }

    private fun doNetworkRestart() {
        if (!pendingNetworkRestart) return
        if (isRestarting) {
            Log.i(TAG, "⏭️  doNetworkRestart — allaqachon ketmoqda")
            return
        }

        pendingNetworkRestart = false
        isRestarting = true
        try {
            Log.i(TAG, "🔄 doNetworkRestart boshlandi")

            // 1. underlying network yangilash
            updateUnderlyingNetworksFromSystem()

            // 2. ★ Validated network kutish (2s dan keyin qayta)
            val active = pickPhysicalNetwork()
            if (active == null) {
                Log.w(TAG, "⚠️ active network null — backoff bilan qayta")
                retryNetworkRestartLater()   // NV-BATT-02
                return
            }
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(active)
            if (caps == null || !caps.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                Log.w(TAG, "⚠️ network hali validated emas — backoff bilan qayta")
                retryNetworkRestartLater()   // NV-BATT-02
                return
            }

            // 3. ★ TO'LIQ RESTART
            val saved = lastConnectIntent
            if (saved != null && server != null) {
                Log.i(TAG, "🔄 VPN TO'LIQ RESTART")

                // a) UI ga xabar — "ulanmoqda"
                broadcast("reconnecting")

                // NV-KS-02: AVVAL bloklaymiz (eski tunnel hali tirik), KEYIN eskisini yopamiz.
                // Eski tartib (avval yopish, keyin bloklash) har safar ~0.7-1.5 s REAL IP oshkor qilardi.
                // startBlockTun() faol blokda hech narsa qilmaydi; kill-switch o'chiq bo'lsa ham zararsiz.
                stopHealthWatch()
                applyKillSwitch(false)

                // Eski tunnelni yopish (blok allaqachon faol)
                synchronized(lifecycleLock) {
                    try { server?.closeService() } catch (_: Throwable) {}
                    try { server?.close() } catch (_: Throwable) {}
                    try { tun?.close() } catch (_: Throwable) {}
                    server = null
                    tun = null
                }

                // c) 1 sekund kutish
                try { Thread.sleep(1500) } catch (_: InterruptedException) {}

                // d) Yangi ulanish
                val my = opSeq.incrementAndGet()
                runConnect(saved, my)
                Log.i(TAG, "✅ VPN qayta ulanish boshlandi")
                lastRestartTime = System.currentTimeMillis()
            } else {
                Log.w(TAG, "⚠️ lastConnectIntent yoki server null")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "networkRestart xato", t)
        } finally {
            isRestarting = false
        }
    }

    /**
     * VpnService.setUnderlyingNetworks() ni tizimdan yangilash.
     * WiFi ↔ Cellular almashganda chaqiriladi.
     */
    private fun updateUnderlyingNetworksFromSystem() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            val active = pickPhysicalNetwork()
            if (active != null) {
                val result = setUnderlyingNetworks(arrayOf(active))
                underlyingNetwork = active
                Log.i(TAG, "⭐ setUnderlyingNetworks yangilandi: " +
                    "$active (result=$result)")
            } else {
                setUnderlyingNetworks(null)
                Log.w(TAG, "⚠️ activeNetwork null — setUnderlyingNetworks(null)")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "updateUnderlyingNetworksFromSystem xato", t)
        }
    }

    /**
     * Tarmoq almashganda tunnelni qayta ulash (2s debounce).
     * Bir nechta onAvailable/onLost chaqirilsa — bitta restart.
     */
    /**
     * ★ FIX122-LOOP: tarmoq baseline'ini tozalash.
     *
     * Xizmat to'xtaganda/keyingi ulanishda chaqiriladi — keyingi
     * birinchi `onAvailable` yana "joriy tarmoq" bo'lib yozilsin.
     */
    private fun resetNetworkBaseline() {
        networkBaselineReady = false
        lastNetworkHandle = 0L
        netRetryCount.set(0)   // NV-BATT-02
        Log.i(TAG, "🔰 Tarmoq baseline tozalandi")
    }

    private fun scheduleNetworkRestart(delayMs: Long = 8000L) {
        val now = System.currentTimeMillis()
        // ★ Takroriy rejalashtirishni oldini olish
        if (now - restartScheduledTime < 3000L) {
            Log.i(TAG, "⏭️  scheduleNetworkRestart — allaqachon rejalashtirilgan")
            return
        }
        restartScheduledTime = now
        netRetryCount.set(0)   // NV-BATT-02: yangi tashqi hodisa - hisob boshidan
        pendingNetworkRestart = true
        networkRestartHandler.removeCallbacks(networkRestartRunnable)
        networkRestartHandler.postDelayed(networkRestartRunnable, delayMs)
        Log.i(TAG, "⏰ Network restart rejalashtirildi (${delayMs}ms)")
    }

    /**
     * VPN BO'LMAGAN eng yaxshi tarmoqni topadi (Wi-Fi/Ethernet > mobil, validated afzal).
     * VPN ishlayotganda cm.activeNetwork VPN'ning O'ZI bo'ladi — uni underlying
     * qilib bo'lmaydi, shuning uchun allNetworks bo'yicha qidiramiz.
     */
    private fun pickPhysicalNetwork(): android.net.Network? {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            var best: android.net.Network? = null
            var bestScore = -1
            @Suppress("DEPRECATION")
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                var score = 0
                if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 4
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) score += 2
                else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) score += 1
                if (score > bestScore) { best = n; bestScore = score }
            }
            best
        } catch (t: Throwable) {
            Log.w(TAG, "pickPhysicalNetwork xato: ${t.message}")
            null
        }
    }

// ═══════ PLATFORM INTERFACE ═══════
    private val platform = object : PlatformInterface {


        override fun openTun(options: TunOptions): Int {
            Log.i(TAG, "═══ openTun CHAQIRILDI ═══")
            val builder = Builder()
            builder.setSession("NurVPN")

            // ★ Manzil faqat libbox config'dan keladi — qo'lda qo'shmaymiz
            val it4 = options.inet4Address
            var addrCount = 0
            while (it4.hasNext()) {
                val p = it4.next()
                Log.i(TAG, "libbox inet4: ${p.address()}/${p.prefix()}")
                builder.addAddress(p.address(), p.prefix())
                addrCount++
            }
            Log.i(TAG, "openTun: $addrCount libbox address")
            var hasV6Addr = false
            val it6 = options.inet6Address
            while (it6.hasNext()) {
                val p = it6.next()
                runCatching { builder.addAddress(p.address(), p.prefix()) }
                    .onSuccess { hasV6Addr = true }
            }
            val rt4 = options.inet4RouteAddress
            var rtCount = 0
            while (rt4.hasNext()) {
                val p = rt4.next()
                Log.i(TAG, "addRoute v4: ${p.address()}/${p.prefix()}")
                builder.addRoute(p.address(), p.prefix())
                rtCount++
            }
            Log.i(TAG, "Jami v4 route: $rtCount")
            if (rtCount == 0) {
                Log.w(TAG, "BO'SH route -> 0.0.0.0/0 qo'shamiz")
                builder.addRoute("0.0.0.0", 0)
            }
            val rt6 = options.inet6RouteAddress
            while (rt6.hasNext()) {
                val p = rt6.next()
                runCatching { builder.addRoute(p.address(), p.prefix()) }
            }
            // ═══ DNS LEAK PROTECTION ═══
            // 1. DNS prefs'dan
            // NV-LEAK-03: connectLocked() bilan bir xil tozalash. Hostname / bo'sh joy / vergulli qiymat
            //   addDnsServer()'da jimgina yiqilib, tizim DNS'siz qolmasin (config esa 1.1.1.1 ishlatardi).
            val dnsPref = (getSharedPreferences("main", Context.MODE_PRIVATE)
                .getString("dns", "1.1.1.1") ?: "1.1.1.1")
                .trim().removePrefix("[").removeSuffix("]")
                .let { if (SingBoxConfig.isIpAddress(it)) it else "1.1.1.1" }
            val appCtx = this@NurVpnService
            val dnsLeakEnabled = DNSLeakProtection.isEnabled(appCtx)
            val ipv6Blocked = IPv6Blocker.isBlocked(appCtx)
            Log.i(TAG, "DNS: pref=$dnsPref, leakProtect=$dnsLeakEnabled, ipv6Block=$ipv6Blocked")

            // 2. IPv4 DNS — har doim (VPN orqali)
            if (dnsPref.isNotEmpty()) {
                runCatching { builder.addDnsServer(dnsPref) }
                    .onFailure { Log.w(TAG, "addDnsServer v4 xato: ${it.message}") }
            }

            // 3. IPv6 siyosati:
            //    A) IPv6 bloklangan → DNS va route qo'shilmaydi (IPv6 o'chiriladi)
            //    B) IPv6 bloklanmagan + DNS leak ON → IPv6 DNS + route (VPN orqali)
            //    C) Ikkalasi OFF → IPv6 ochiq (leak xavfi)
            when {
                ipv6Blocked -> {
                    Log.i(TAG, "IPv6 bloklangan — ::/0 route qo'shamiz (leak oldini olish)")
                    // MUHIM: IPv6 route qo'shmasak, tizim pastdagi interfeysdan (ccmni1)
                    // foydalanadi va IPv6 LEAK bo'ladi.
                    // ::/0 route qo'shsak, IPv6 trafik VPN ichidan o'tadi.
                    runCatching { builder.addRoute("::", 0) }
                        .onFailure { Log.w(TAG, "addRoute v6 xato: ${it.message}") }
                }
                dnsLeakEnabled -> {
                    // IPv6 DNS — VPN orqali
                    if (hasV6Addr) {
                        runCatching { builder.addDnsServer("2606:4700:4700::1111") }
                            .onFailure { Log.w(TAG, "addDnsServer v6 xato: ${it.message}") }
                    }
                    // IPv6 route — VPN orqali
                    runCatching { builder.addRoute("::", 0) }
                        .onFailure { Log.w(TAG, "addRoute v6 xato: ${it.message}") }
                    Log.i(TAG, "IPv6 VPN orqali (leak himoya ON)")
                }
                else -> {
                    // Ikkalasi ham OFF — IPv6 route qo'shamiz (leak himoyasiz)
                    runCatching { builder.addRoute("::", 0) }
                    Log.w(TAG, "IPv6 ochiq — DNS leak xavfi bor!")
                }
            }
            // ★ FIX: MTU validatsiyasi (0 yoki juda kichik bo'lsa crash)
            val safeMtu = if (options.mtu in 576..9000) options.mtu else 1500
            builder.setMtu(safeMtu)
            Log.i(TAG, "TUN MTU = $safeMtu (libbox: ${options.mtu})")
            // ★ FIX: setBlocking OLIB TASHLANDI
            // (sing-box o'zi strict_route ni TUN ichida boshqaradi)
            // ═══════ SPLIT TUNNELING — EXCLUSIVE MODE ═══════
            // Replit AI: addAllowedApplication va addDisallowedApplication
            // birga chaqirilmaydi (mutually exclusive)

            val includePackages = linkedSetOf<String>()
            val excludePackages = linkedSetOf<String>()

            val inc = options.includePackage
            while (inc.hasNext()) includePackages.add(inc.next())

            val exc = options.excludePackage
            while (exc.hasNext()) excludePackages.add(exc.next())

            val splitMode = SplitTunnelStore.getMode(this@NurVpnService)
            val selectedApps = SplitTunnelStore.getApps(this@NurVpnService)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()

            Log.i(TAG, "SPLIT: mode=$splitMode, apps=${selectedApps.size}")

            when (splitMode) {
                SplitTunnelStore.MODE_WHITELIST -> {
                    // FAQAT addAllowedApplication
                    val allowed = linkedSetOf<String>()
                    allowed.addAll(includePackages)
                    allowed.addAll(selectedApps)
                    allowed.remove(packageName)  // o'zimizni chiqaramiz

                    var addedAllowed = 0
                    for (pkg in allowed) {
                        try {
                            builder.addAllowedApplication(pkg)
                            addedAllowed++
                            Log.d(TAG, "WHITELIST: $pkg")
                        } catch (e: Exception) {
                            Log.w(TAG, "WHITELIST fail $pkg: ${e.message}")
                        }
                    }
                    // Android qoidasi: Allowed va Disallowed ni birga ishlatib bo'lmaydi.
                    if (addedAllowed == 0) {
                        runCatching { builder.addDisallowedApplication(packageName) }
                    }
                }
                SplitTunnelStore.MODE_BLACKLIST -> {
                    // FAQAT addDisallowedApplication
                    val disallowed = linkedSetOf<String>()
                    disallowed.addAll(excludePackages)
                    disallowed.addAll(selectedApps)
                    disallowed.add(packageName)  // o'zimizni chiqaramiz

                    for (pkg in disallowed) {
                        try {
                            builder.addDisallowedApplication(pkg)
                            Log.d(TAG, "BLACKLIST: $pkg")
                        } catch (e: Exception) {
                            Log.w(TAG, "BLACKLIST fail $pkg: ${e.message}")
                        }
                    }
                }
                else -> {
                    // MODE_ALL — hamma VPN orqali, faqat o'zimiz tashqarida
                    val disallowed = linkedSetOf<String>()
                    disallowed.addAll(excludePackages)
                    disallowed.add(packageName)

                    for (pkg in disallowed) {
                        try {
                            builder.addDisallowedApplication(pkg)
                            Log.d(TAG, "ALL: $pkg")
                        } catch (e: Exception) {
                            Log.w(TAG, "ALL fail $pkg: ${e.message}")
                        }
                    }
                }
            }
            // ★ setBlocking() kill-switch EMAS (u fd'ni blocking rejimga o'tkazib,
            //   libbox o'qishini qotirib qo'yishi mumkin). Haqiqiy kill-switch:
            //   Android Sozlamalar → VPN → NurVPN → "Always-on" + "VPN'siz ulanishni bloklash".
            if (Build.VERSION.SDK_INT >= 29) {
                val cmM = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                val capsM = pickPhysicalNetwork()?.let { cmM.getNetworkCapabilities(it) }
                builder.setMetered(capsM?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true)
            }

            // ★★★ MUHIM: real upstream network'ni o'rnatamiz ★★★
            val un: android.net.Network? =
                this@NurVpnService.underlyingNetwork ?: pickPhysicalNetwork()
            if (un != null) {
                try {
                    val arr = arrayOf<android.net.Network>(un)
                    builder.setUnderlyingNetworks(arr)
                    Log.i(TAG, "setUnderlyingNetworks($un)")
                } catch (t: Throwable) {
                    Log.e(TAG, "setUnderlyingNetworks fail", t)
                }
            } else {
                try {
                    builder.setUnderlyingNetworks(null)
                    Log.i(TAG, "setUnderlyingNetworks(null)")
                } catch (ignored: Throwable) {}
            }
            // ★★★ MUHIM: o'zimizni VPN'dan chiqarish HAR BIR rejimda
            // (MODE_WHITELIST, MODE_BLACKLIST, MODE_ALL)
            // ═══ ENDI YUQORIDAGI when ICHIDA BAJARILDI ═══

            try {
                tun = builder.establish()
                if (tun == null && blockTun != null) {
                    // NV-KS-03: bloklovchi TUN kutilmaganda to'sqinlik qilsa - yopib, bir marta qayta urinamiz
                    Log.w(TAG, "establish() null (blok faol) - blokni yopib qayta uriniladi")
                    runCatching { blockTun?.close() }
                    blockTun = null
                    tun = builder.establish()
                }
                if (tun == null) throw Exception("TUN ochilmadi (establish null qaytardi)")
            } catch (e: Exception) {
                Log.e(TAG, "establish() XATO: ${e.message}", e)
                throw e
            }
            Log.i(TAG, "═══ TUN OCHILDI: fd=${tun!!.fd} ═══")
            // NV-KS-03: bloklovchi TUN bo'lsa, yangi (asosiy) TUN'ning establish() chaqiruvi uni tizim
            // darajasida ATOMIK almashtiradi (OpenVPN "persist-tun" bilan bir xil) - orada bo'shliq yo'q.
            // ESKI KOD shu yerda blokni QAYTA ochardi: oxirgi establish() g'olib bo'lgani uchun bu YANGI
            // TUN'ni o'chirib qo'yardi, keyin applyKillSwitch(true) blokni yopganda VPN umuman qolmasdi.
            // Endi eski blok fd'sini faqat yopamiz (u allaqachon o'lik).
            runCatching { blockTun?.close() }
            blockTun = null
            return tun!!.fd
        }

        override fun autoDetectInterfaceControl(fd: Int) {
            Log.d(TAG, "protect fd=$fd")
            val ok = protect(fd)
            Log.d(TAG, "protect(fd=$fd) -> $ok")
        }

        override fun clearDNSCache() { }

        private var ifaceCallback: android.net.ConnectivityManager.NetworkCallback? = null

        private fun isTunOrVpn(name: String, caps: android.net.NetworkCapabilities?): Boolean {
            val tun = name.startsWith("tun") || name.startsWith("ppp") ||
                name.startsWith("ipsec")
            val vpn = caps != null && caps.hasTransport(
                android.net.NetworkCapabilities.TRANSPORT_VPN)
            val r = tun || vpn
            Log.i(TAG, "isTunOrVpn(name=$name, tun=$tun, vpn=$vpn) -> $r")
            return r
        }

        private fun pushDefaultInterface(l: InterfaceUpdateListener) {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                    as android.net.ConnectivityManager

                // Eng yaxshi nomzodni topamiz: tun/vpn BO'LMAGAN, INTERNET bor
                var bestName: String? = null
                var bestIdx = 0
                var bestMetered = false

                for (n in cm.allNetworks) {
                    val lp = cm.getLinkProperties(n) ?: continue
                    val name = lp.interfaceName ?: continue
                    val caps = cm.getNetworkCapabilities(n)
                    if (isTunOrVpn(name, caps)) continue
                    if (caps == null) continue
                    if (!caps.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET))
                        continue
                    // Validated network afzal
                    bestName = name
                    bestIdx = java.net.NetworkInterface.getByName(name)?.index ?: 0
                    bestMetered = !caps.hasCapability(
                        android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    if (caps.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                        break
                }

                if (bestName.isNullOrEmpty()) {
                    Log.w(TAG, "pushDefaultInterface: mos interfeys topilmadi")
                    return
                }

                Log.i(TAG, "═══ updateDefaultInterface(name=$bestName, idx=$bestIdx, metered=$bestMetered) ═══")
                l.updateDefaultInterface(bestName, bestIdx, bestMetered, false)
            } catch (t: Throwable) {
                Log.e(TAG, "pushDefaultInterface fail", t)
            }
        }

        override fun startDefaultInterfaceMonitor(l: InterfaceUpdateListener?) {
            Log.i(TAG, "startDefaultInterfaceMonitor")
            if (l == null) return
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                    as android.net.ConnectivityManager
                pushDefaultInterface(l)
                val req = android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) {
                        val handle = network.networkHandle
                        val now = System.currentTimeMillis()
                        Log.i(TAG, "onAvailable: $network (handle=$handle)")
                        pushDefaultInterface(l)

                        // ═══════════════════════════════════════════════
                        //  ★ FIX122-LOOP: BIRINCHI hodisa — baseline
                        //
                        //  VPN birinchi yoqilganda bu FAQAT "joriy tarmoq" ni
                        //  yozib olish bo'lishi kerak, RESTART EMAS.
                        //
                        //  Avval bu yerda restart rejalashtirilardi, chunki
                        //  lastRestartTime=0 va lastNetworkHandle=0 edi —
                        //  ikkala tekshiruv ham "o'tib ketardi". Natijada
                        //  VPN o'zi ishga tushishi bilan restart bo'lardi.
                        // ═══════════════════════════════════════════════
                        if (!networkBaselineReady) {
                            networkBaselineReady = true
                            lastNetworkHandle = handle
                            lastRestartTime = now   // cooldown DARHOL boshlanadi
                            Log.i(TAG, "🔰 Baseline tarmoq yozildi (handle=$handle) " +
                                "— restart YO'Q")
                            this@NurVpnService.updateUnderlyingNetworksFromSystem()
                            return
                        }

                        // ═══ QAT'IY FILTER ═══
                        // 1. Restart ketmoqda? — skip
                        if (isRestarting) {
                            Log.i(TAG, "⏭️  Skip (restart ketmoqda)")
                            return
                        }
                        // 2. Cooldown? — skip (lastRestartTime endi 0 emas)
                        if (lastRestartTime > 0 &&
                            now - lastRestartTime < MIN_RESTART_INTERVAL_MS) {
                            Log.i(TAG, "⏭️  Skip (cooldown ${(now - lastRestartTime) / 1000}s)")
                            return
                        }
                        // 3. Handle bir xil? — skip (bu bizning TUN'imiz)
                        if (handle == lastNetworkHandle) {
                            Log.i(TAG, "⏭️  Skip (bir xil handle)")
                            return
                        }

                        Log.i(TAG, "✅ Yangi tarmoq — restart rejalashtirildi")
                        lastNetworkHandle = handle
                        this@NurVpnService.updateUnderlyingNetworksFromSystem()
                        this@NurVpnService.scheduleNetworkRestart(NETWORK_STABILIZE_MS)
                    }
                    override fun onLost(network: android.net.Network) {
                        val handle = network.networkHandle
                        val now = System.currentTimeMillis()
                        Log.i(TAG, "onLost: $network (handle=$handle)")
                        pushDefaultInterface(l)
                        val curL = this@NurVpnService.underlyingNetwork
                        if (curL != null && network != curL) return

                        // ★ FIX122-LOOP: baseline tayyor bo'lmasa — restart yo'q
                        if (!networkBaselineReady) {
                            Log.i(TAG, "⏭️  Skip (baseline hali tayyor emas)")
                            return
                        }
                        if (isRestarting) {
                            Log.i(TAG, "⏭️  Skip (restart ketmoqda)")
                            return
                        }
                        if (lastRestartTime > 0 &&
                            now - lastRestartTime < MIN_RESTART_INTERVAL_MS) {
                            Log.i(TAG, "⏭️  Skip (cooldown)")
                            return
                        }
                        Log.i(TAG, "✅ Tarmoq yo'qoldi — restart rejalashtirildi")
                        // ★★★ C5 KRITIK TUZATISH (2026-11-15) ★★★
                        // Tarmoq yo'qoldi, lekin restart 8 soniya kutadi
                        // (NETWORK_STABILIZE_MS). SHU OYNADA tunnel uzilgan
                        // tarmoqqa bog'lanib qoladi va trafik ODDIY YO'LGA
                        // o'tib, REAL IP OSHKOR BO'LADI.
                        //   (Qurilmada tasdiqlangan: TUN 10+ marta yo'qolgan,
                        //    blok faqat 1 marta ishlagan.)
                        // DARHOL bloklaymiz — restart tugagach ochiladi.
                        applyKillSwitch(false)
                        lastRestartTime = now
                        this@NurVpnService.scheduleNetworkRestart(NETWORK_STABILIZE_MS)
                    }
                    override fun onLinkPropertiesChanged(
                        network: android.net.Network,
                        lp: android.net.LinkProperties
                    ) {
                        // ★ Faqat interfeys yangilash — RESTART EMAS
                        pushDefaultInterface(l)
                    }
                    override fun onCapabilitiesChanged(
                        network: android.net.Network,
                        caps: android.net.NetworkCapabilities
                    ) {
                        val nowP = System.currentTimeMillis()
                        if (nowP - this@NurVpnService.lastCapPush > 3000L) {
                            this@NurVpnService.lastCapPush = nowP
                            pushDefaultInterface(l)
                        }
                        val curC = this@NurVpnService.underlyingNetwork
                        if (curC != null && network != curC) return
                        // NET_PATCH: tarmoq INTERNET yoki VALIDATED yo'qotgan bo'lsa — restart
                        val hasInternet = caps.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        val isValid = caps.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        if (!hasInternet || !isValid) {
                            val now = System.currentTimeMillis()
                            if (now - lastRestartTime >= MIN_RESTART_INTERVAL_MS && !isRestarting) {
                                Log.i(TAG, "onCapabilitiesChanged: degraded — restart")
                                lastRestartTime = now
                                this@NurVpnService.scheduleNetworkRestart(NETWORK_STABILIZE_MS)
                            }
                        }
                    }
                }
                ifaceCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
                ifaceCallback = cb
                cm.registerNetworkCallback(req, cb)
            } catch (t: Throwable) {
                Log.e(TAG, "startDefaultInterfaceMonitor fail", t)
            }
        }

        override fun closeDefaultInterfaceMonitor(l: InterfaceUpdateListener?) {
            Log.i(TAG, "═══ closeDefaultInterfaceMonitor ═══")
            try {
                ifaceCallback?.let {
                    val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                        as android.net.ConnectivityManager
                    cm.unregisterNetworkCallback(it)
                }
            } catch (ignored: Throwable) {}
            ifaceCallback = null
        }

        override fun findConnectionOwner(
            protocol: Int, sourceAddress: String?, sourcePort: Int,
            destinationAddress: String?, destinationPort: Int
        ): ConnectionOwner = ConnectionOwner()

        override fun getInterfaces(): NetworkInterfaceIterator {
            val list = ArrayList<io.nekohasekai.libbox.NetworkInterface>()
            try {
                for (jni in java.util.Collections.list(
                        java.net.NetworkInterface.getNetworkInterfaces())) {
                    try {
                        // loopback va past interfeyslarni o'tkazib yuboramiz
                        if (jni.isLoopback) continue
                        if (!jni.isUp) continue

                        val ni = io.nekohasekai.libbox.NetworkInterface()
                        ni.setName(jni.name)
                        ni.setIndex(jni.index)
                        ni.setMTU(if (jni.mtu > 0) jni.mtu else 1500)
                        var flags = 0
                        if (jni.isUp) flags = flags or 0x1
                        if (jni.supportsMulticast()) flags = flags or 0x1000
                        ni.setFlags(flags)

                        // ═══ CIDR formatida manzillar ═══
                        val addrs = ArrayList<String>()
                        for (ifa in jni.interfaceAddresses) {
                            try {
                                val ia = ifa.address ?: continue
                                val ha = ia.hostAddress ?: continue
                                val prefix = ifa.networkPrefixLength.toInt()
                                val clean = if (ha.contains("%"))
                                    ha.substringBefore("%") else ha
                                addrs.add("$clean/$prefix")
                            } catch (t: Throwable) {}
                        }
                        ni.setAddresses(stringIterator(addrs))
                        ni.setDNSServer(stringIterator(emptyList()))
                        ni.setMetered(false)

                        // ★ sing-box NetworkInterface.Type:
                        //   0=wifi, 1=cellular, 2=ethernet, 3=other (log bilan tasdiqlangan)
                        val t = when {
                            jni.name.startsWith("wlan") -> 0 // WiFi
                            jni.name.startsWith("rmnet") ||
                                jni.name.startsWith("ccmni") ||
                                jni.name.startsWith("pdp") -> 1  // Cellular
                            jni.name.startsWith("eth") -> 2    // Ethernet
                            else -> 3  // Other (tun, dummy, ...)
                        }
                        ni.setType(t)
                        list.add(ni)
                        Log.i(TAG, "iface: ${jni.name} idx=${jni.index} addrs=$addrs")
                    } catch (t: Throwable) {
                        Log.w(TAG, "skip ${jni.name}: ${t.message}")
                    }
                }
                Log.i(TAG, "getInterfaces() -> ${list.size} ta (CIDR)")
            } catch (t: Throwable) {
                Log.e(TAG, "getInterfaces fail", t)
            }
            return object : NetworkInterfaceIterator {
                private var i = 0
                override fun hasNext(): Boolean = i < list.size
                override fun next(): io.nekohasekai.libbox.NetworkInterface =
                    list[i++]
            }
        }

        private fun stringIterator(list: List<String>):
            io.nekohasekai.libbox.StringIterator {
            return object : io.nekohasekai.libbox.StringIterator {
                private var i = 0
                override fun hasNext(): Boolean = i < list.size
                override fun next(): String = list[i++]
                override fun len(): Int = list.size
            }
        }

        override fun includeAllNetworks(): Boolean = false

        override fun localDNSTransport(): LocalDNSTransport? = null

        override fun readWIFIState(): WIFIState? = null

        override fun sendNotification(n: io.nekohasekai.libbox.Notification?) { }

        override fun cancelNotification(identifier: String, typeID: Int) {
            // Yangi libbox talab qiladi — notification bekor qilish
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE)
                        as android.app.NotificationManager
                nm.cancel(identifier, typeID)
            } catch (t: Throwable) {
                Log.w(TAG, "cancelNotification xato: ${t.message}")
            }
        }

        override fun underNetworkExtension(): Boolean = false

        override fun usePlatformAutoDetectInterfaceControl(): Boolean {
            Log.i(TAG, "usePlatformAutoDetect")
            return true
        }

        override fun useProcFS(): Boolean = false

        // ═══ YANGI METODLAR (1.14+) ═══


        override fun checkPlatformShell() { }

        override fun closeNeighborMonitor(l: NeighborUpdateListener?) { }

        override fun createBridge(options: BridgeOptions?): BridgeSession? = null

        override fun lookupSFTPServer(): String? = null

        override fun lookupUser(username: String?): PlatformUser? = null

        override fun openShellSession(
            user: PlatformUser?, command: String?,
            args: StringIterator?, env: String?,
            rows: Int, cols: Int
        ): ShellSession? = null

        override fun readSystemSSHHostKey(): String? = null

        override fun registerMyInterface(name: String?) { }

        override fun startNeighborMonitor(l: NeighborUpdateListener?) { }

        override fun tailscaleHostname(): String? = null

        override fun usePlatformBridge(): Boolean = false

        override fun usePlatformShell(): Boolean = false
    }

    // ═══════ COMMAND SERVER HANDLER ═══════
    private val handler = object : CommandServerHandler {
        override fun getSystemProxyStatus(): SystemProxyStatus =
            SystemProxyStatus()

        override fun serviceReload() { }

        override fun serviceStop() {
            stopSelf()
        }

        override fun setSystemProxyEnabled(enabled: Boolean) { }

        override fun writeDebugMessage(message: String?) {
            if (message != null) {
                Log.i(TAG, "[box] $message")
                com.nurvpn.app.core.LogBuffer.add("[box] $message")
            }
        }

        // ═══ YANGI METODLAR (1.14+) ═══

        override fun connectSSHAgent(): Int = -1

        override fun triggerNativeCrash() { }
    }

    // ═══════ LIFECYCLE ═══════

    /** start / stop / pause / resume amallari ketma-ket bajariladi. */
    private val lifecycleLock = Any()

    /** Har bir yangi amal raqamni oshiradi — eskisi o'zini bekor qiladi. */
    private val opSeq = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile private var lastState: String = "disconnected"

    // ═══════════════════════════════════════════════════════════════════
    // ★ C5 KILL-SWITCH — BLACKHOLE TUN
    // ═══════════════════════════════════════════════════════════════════
    // Foydalanuvchi qarori (2026-11-15): ilova O'ZI bloklasin, tizim
    // "Always-on VPN" sozlamasi kerak emas.
    //
    // MEXANIZM: tunnel uzilganda ROUTESIZ TUN ochamiz. Tizim barcha
    // trafikni unga yo'naltiradi (u default route egasi), lekin biz
    // hech narsa o'qimaymiz -> paketlar QORA TUYNUQQA tushadi.
    // DNS ham qo'yilmaydi -> DNS so'rovlar ham o'ladi.
    //
    // Natija: real IP HECH QACHON oshkor bo'lmaydi.
    // ═══════════════════════════════════════════════════════════════════

    /** Kill-switch yoqilganmi? */
    private fun killSwitchOn(): Boolean =
        try { com.nurvpn.app.storage.KillSwitchStore.isEnabled(this@NurVpnService) } catch (t: Throwable) { false }

    /**
     * Bloklovchi TUN ochadi (kill-switch).
     *
     * ⚠️ ROUTE YO'Q — ataylab. Tizim "VPN bor" deb biladi va default
     *    route'ni shunga o'giradi; biz paketlarni o'qimaymiz.
     *
     * @return `true` — blok faol.
     */
    private fun startBlockTun(): Boolean {
        if (blockTun != null) {
            Log.i(TAG, "🛡 KS: blok allaqachon faol")
            return true          // allaqachon faol
        }
        if (!killSwitchOn()) {
            Log.i(TAG, "🛡 KS: sozlama O'CHIQ — blok kerak emas")
            return false
        }
        Log.i(TAG, "🛡 KS: blok ochilmoqda...")
        return try {
            // ★ Builder — VpnService'ning INNER class'i, shuning uchun
            //   tashqi sinf orqali chaqiriladi (`this@NurVpnService`).
            val b = this@NurVpnService.Builder()

            // ── ★★★ C5 KRITIK TUZATISH (2026-11-15) ★★★ ──────────────
            // ILGARI: route QO'SHILMASDI → Android VPN hech narsani
            //         tutmasdi → trafik ODDIY tarmoqdan chiqib, REAL IP
            //         OSHKOR BO'LARDI. (Qurilmada tasdiqlangan: blok paytida
            //         `inbound connection to 1.1.1.1:853` o'tgan.)
            //
            // ENDI: 0.0.0.0/0 + ::/0 qo'shamiz → BARCHA trafik shu TUN'ga
            //       yo'naltiriladi. Biz uni O'QIMAYMIZ → paketlar qora
            //       tuynuqqa tushadi → hech qanday IP oshkor bo'lmaydi.
            //
            // ⚠️ MUHIM: paketni o'qish (read) SHART EMAS. Tizim yozadi,
            //    biz o'qimaymiz — bu Android'da to'liq blok beradi.
            // ───────────────────────────────────────────────────────────
            b.addAddress("10.255.255.1", 32)
            b.addAddress("fd00:0:0:0:0:0:0:1", 128)
            b.setMtu(1280)

            // ★★ BARCHA trafik — bloklovchi TUN orqali (qora tuynuq)
            b.addRoute("0.0.0.0", 0)
            b.addRoute("::", 0)

            // ✅ O'ZIMIZNI blokdan chiqaramiz — ilova UI/sozlamalar ishlashi uchun.
            //    (`addDisallowedApplication` faqat o'zimizni chiqaradi;
            //     BOSHQA ilovalar blokda qoladi.)
            runCatching { b.addDisallowedApplication(this@NurVpnService.packageName) }

            blockTun = b.establish()
            val ok = blockTun != null
            android.util.Log.w(TAG,
                if (ok) "🛡 KILL-SWITCH FAOLLASHDI — trafik bloklandi (fd=${blockTun?.fd})"
                else "⚠️ Kill-switch TUN ochilmadi — establish() null qaytardi")
            ok
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "Kill-switch TUN xatosi", t)
            false
        }
    }

    /** Bloklovchi TUN ni yopadi (tunnel tiklandi). */
    private fun stopBlockTun() {
        if (blockTun == null) return
        runCatching { blockTun?.close() }
        blockTun = null
        android.util.Log.i(TAG, "🛡 Kill-switch o'chdi — trafik tiklandi")
    }

    /**
     * Tunnel uzilganda chaqiriladi: kill-switch yoqilgan bo'lsa bloklaydi.
     * Tunnel tiklanganda: blokni ochadi.
     */
    private fun applyKillSwitch(tunnelAlive: Boolean) {
        if (tunnelAlive) stopBlockTun() else startBlockTun()
    }

    // NV-KS-02: "seans" = foydalanuvchi ULAGAN tunnel (connectLocked muvaffaqiyatli tugagan).
    //   STOP / PAUSE / xizmat o'chishi seansni tugatadi. Seans davomida tunnel qanday sababdan
    //   bo'lmasin yo'qolsa (tarmoq almashishi, server almashtirish, ulanish xatosi) trafik
    //   bloklanadi va tunnel tiklanguncha yoki foydalanuvchi "Uzish"ni bosguncha shunday qoladi.
    //   Seans bo'lmasa (birinchi ulanish muvaffaqiyatsiz) bloklamaymiz - foydalanuvchi himoyasiz edi.
    @Volatile private var sessionUp = false

    // NV-MTU-AUTO: MASQUE ulanishi uchun avtomatik MTU; -1 = configdagi o'z MTU'si.
    @Volatile private var masqueMtuStep = -1

    private fun activeMasqueMtu(): Int? =
        if (masqueMtuStep in SingBoxConfig.MASQUE_MTU_STEPS.indices)
            SingBoxConfig.MASQUE_MTU_STEPS[masqueMtuStep] else null

    private fun rotateMasqueMtu(reason: String) {
        masqueMtuStep = SingBoxConfig.nextMasqueMtuStep(masqueMtuStep)
        val mtu = SingBoxConfig.MASQUE_MTU_STEPS[masqueMtuStep]
        Log.w(TAG, "MTU-AUTO: $reason -> keyingi ulanish MTU=$mtu")
        com.nurvpn.app.core.LogBuffer.add("MTU-AUTO: $reason -> MTU=$mtu")
    }

    // NV-KS-02: blok holatida avto-qayta urinish (15 / 30 / 45 s)
    private val holdRetryCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val holdRetryRunnable = Runnable {
        val saved = lastConnectIntent
        if (saved != null && sessionUp && blockTun != null && !isPaused && !isRestarting) {
            rotateMasqueMtu("qayta ulanish urinishi")
            Log.i(TAG, "KS: blok holatida avto-qayta urinish")
            runConnect(saved, opSeq.incrementAndGet())
        }
    }

    /** Ulanish tiklanmadi, lekin blok faol: xizmat TIRIK qoladi (blok xizmatga bog'liq). */
    private fun holdBlocked() {
        Log.w(TAG, "KS: ulanish tiklanmadi - blok saqlanadi (Uzish bosilsa ochiladi)")
        try {
            updateNotification(getString(R.string.nv_notif_ks_blocked), withActions = true)
        } catch (_: Throwable) { }
        // Avto-qayta urinish: 15, 30, 45 s (jami 3 marta); undan keyin faqat qo'lda (Ulanish / Uzish)
        val n = holdRetryCount.incrementAndGet()
        if (n <= 3) networkRestartHandler.postDelayed(holdRetryRunnable, 15_000L * n)
    }

    // ===================================================================
    // NV-KS-06: "ON, lekin internet yo'q" detektori.
    // POLLING YO'Q: VPN tarmog'ining NET_CAPABILITY_VALIDATED holatini TIZIMNING o'zi tekshiradi,
    // biz faqat holat O'ZGARGANDA uyg'onamiz (batareya sarfi ~0).
    //  * VPN tarmog'i VALIDATED emas, fizik tarmoq esa VALIDATED -> aybdor tunnel -> bildirishnoma.
    //  * Avval VALIDATED bo'lgan tunnel keyin buzilsa -> 5 daqiqada 1 marta avto-qayta ulanish.
    // Eslatma: bu Android'ning o'z tekshiruvi (Google probe) - u bloklangan serverlarda soxta
    // signal berishi mumkin; kerak bo'lmasa connectLocked() dagi startHealthWatch() ni o'chiring.
    // ===================================================================
    private val NO_INET_GRACE_MS = 30_000L
    private val healthHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var vpnHealthCb: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var vpnWasValidated = false
    @Volatile private var noInternetFlag = false
    @Volatile private var healthTimerArmed = false
    @Volatile private var lastHealthRecovery = 0L
    private val noInternetRunnable = Runnable { onNoInternetConfirmed() }

    private fun startHealthWatch() {
        stopHealthWatch()
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val req = android.net.NetworkRequest.Builder()
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    network: android.net.Network, caps: android.net.NetworkCapabilities
                ) {
                    onVpnValidated(caps.hasCapability(
                        android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                }
            }
            cm.registerNetworkCallback(req, cb)
            vpnHealthCb = cb
            armHealthTimer()   // birinchi tekshiruv: NO_INET_GRACE_MS ichida VALIDATED bo'lmasa
        } catch (t: Throwable) {
            Log.w(TAG, "startHealthWatch: ${t.message}")
        }
    }

    private fun stopHealthWatch() {
        healthHandler.removeCallbacks(noInternetRunnable)
        healthTimerArmed = false
        noInternetFlag = false
        vpnWasValidated = false
        val cb = vpnHealthCb ?: return
        vpnHealthCb = null
        try {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager)
                .unregisterNetworkCallback(cb)
        } catch (_: Throwable) { }
    }

    private fun armHealthTimer() {
        if (healthTimerArmed) return          // chastotali callback taymerni nolga tushirmasin
        healthTimerArmed = true
        healthHandler.postDelayed(noInternetRunnable, NO_INET_GRACE_MS)
    }

    private fun onVpnValidated(valid: Boolean) {
        if (valid) {
            vpnWasValidated = true
            healthTimerArmed = false
            healthHandler.removeCallbacks(noInternetRunnable)
            if (noInternetFlag) {
                noInternetFlag = false
                Log.i(TAG, "VPN interneti TIKLANDI (VALIDATED)")
                if (lastState == "connected") {
                    updateNotification(getString(R.string.notif_connected), withActions = true)
                }
            }
        } else if (lastState == "connected" && !noInternetFlag) {
            armHealthTimer()
        }
    }

    private fun onNoInternetConfirmed() {
        healthTimerArmed = false
        if (lastState != "connected" || isRestarting || isPaused) return
        // Internet VPN'dan emas, tarmoqning o'zidan yo'q bo'lsa - tunnel aybdor emas
        val phys = pickPhysicalNetwork() ?: return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val pc = cm.getNetworkCapabilities(phys)
        if (pc == null || !pc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
        noInternetFlag = true
        Log.w(TAG, "VPN ON, lekin internet YO'Q (fizik tarmoq validated, VPN tarmog'i emas)")
        com.nurvpn.app.core.LogBuffer.add("NO-INTERNET: VPN tarmog'i VALIDATED emas")
        updateNotification(getString(R.string.nv_notif_no_internet), withActions = true)
        // NV-SUB-05: sabab obuna limiti (trafik / muddat) bo'lishi mumkin - tarmoqdan tekshirib aniq xabar
        // beramiz va foydasiz qayta ulanishni o'tkazib yuboramiz.
        val link = resolveLink(lastConnectIntent)
        Thread {
            val st = try { limitStateForLink(link, 8000) } catch (_: Throwable) { SubLimit.State.OK }
            if (st != SubLimit.State.OK) {
                Log.w(TAG, "LIMIT: $st - internet yo'qligining sababi shu")
                updateNotification(getString(if (st == SubLimit.State.TRAFFIC) R.string.nv_notif_limit_traffic
                                             else R.string.nv_notif_limit_expired), withActions = true)
                scheduleLimitRecheck(link)   // NV-SUB-07
                return@Thread
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (vpnWasValidated && now - lastHealthRecovery > 5 * 60_000L) {
                lastHealthRecovery = now
                rotateMasqueMtu("VPN validatsiyasi yo'qoldi")
                Log.i(TAG, "avto-tiklash: tunnel qayta ulanadi")
                scheduleNetworkRestart(1000L)
            }
        }.apply { name = "NurVPN-limitcheck"; isDaemon = true }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "═══ onStartCommand: ${intent?.action}")

        // ═══════════════════════════════════════════════════════════════
        //  ★ FIX123-SYSRESTART: TIZIM TIKLASH — HECH NARSA QILMAYMIZ
        //
        //  QURILMADA TASDIQLANDI: bu blok 23 marta chaqirilgan va
        //  HAR SAFAR `Libbox.setup` + `openTun` qayta bajarilib,
        //  VPN har ~5 sekundda ON/OFF bo'lgan.
        //
        //  `stopSelf(startId)` YETARLI EMAS edi, chunki:
        //    • undan keyin kelgan boshqa START xizmatni tirik saqlaydi
        //    • allaqachon ishga tushgan runConnect() thread davom etadi
        //
        //  Endi: bayroq o'rnatamiz, eski intent'ni unutamiz va
        //  barcha ochiq resurslarni yopamiz. Qayta ishga tushsa ham
        //  hech narsa ochilmaydi.
        // ═══════════════════════════════════════════════════════════════
        if (intent == null) {
            Log.w(TAG, "⚠️  TIZIM TIKLASH (intent=null) — VPN ochilmaydi")
            isSystemRestart = true
            lastConnectIntent = null          // eski intent'ni unutamiz
            opSeq.incrementAndGet()           // barcha eski amallarni bekor qilamiz
            hideForeground()
            Thread {
                synchronized(lifecycleLock) {
                    try { cleanup() } catch (t: Throwable) {
                        Log.e(TAG, "sysRestart cleanup xatosi", t)
                    }
                }
                stopSelf(startId)
            }.apply { name = "NurVPN-sysrestart" }.start()
            return START_NOT_STICKY
        }

        // ═══ PAUSE ═══
        if (intent.getBooleanExtra(MainActivity.EXTRA_PAUSE, false)) {
            Log.i(TAG, "PAUSE so'rovi")
            // ★ C5: PAUSE — foydalanuvchi o'zi to'xtatdi, blok OCHILADI.
            sessionUp = false   // NV-KS-02
            stopBlockTun()
            if (!isPaused) {
                isPaused = true
                val my = opSeq.incrementAndGet()
                broadcast("paused")
                updateNotification(getString(R.string.notif_paused), withActions = true)
                Thread { try {
                    synchronized(lifecycleLock) {
                        if (opSeq.get() == my) cleanup()
                    }
                } catch (t: Throwable) {
                    android.util.Log.e("NurVPN-THREAD", "Thread xatosi: ${t.message}", t)
                }
                }.start()
            }
            return START_NOT_STICKY
        }

        // ═══ RESUME ═══
        // ★ C5: tunnel qayta tiklanmoqda — blokni ochamiz (applyKillSwitch
        //   muvaffaqiyatli ulanishdan keyin ham chaqiriladi).
        if (intent.getBooleanExtra(MainActivity.EXTRA_RESUME, false)) {
            Log.i(TAG, "RESUME so'rovi")
            if (isPaused) {
                isPaused = false
                // ★ FIX123-SYSRESTART: tizim tiklashdan keyin eski intent
                // bilan qayta ulanmaymiz (`lastConnectIntent` null qilingan)
                val saved = lastConnectIntent
                if (saved != null && !isSystemRestart) {
                    runConnect(saved, opSeq.incrementAndGet())
                }
            }
            return START_NOT_STICKY
        }

        // ═══ STOP ═══
        if (intent.getBooleanExtra(MainActivity.EXTRA_STOP, false)) {
            Log.i(TAG, "STOP so'rovi")
            val my = opSeq.incrementAndGet()
            isPaused = false
            // ★ C5: foydalanuvchi O'ZI to'xtatdi — blok ochiladi (ataylab).
            //   Aks holda blok faol qolib, internet abadiy o'lik bo'lardi.
            sessionUp = false   // NV-KS-02
            stopBlockTun()
            hideForeground()
            broadcast("disconnected")
            // Og'ir yopish ishi asosiy oqimda EMAS (ANR bo'lmasin)
            Thread { try {
                synchronized(lifecycleLock) {
                    if (opSeq.get() == my) cleanup()
                }
                // Agar shu orada yangi START kelgan bo'lsa (startId katta) — service to'xtamaydi
                stopSelf(startId)
            } catch (t: Throwable) {
                android.util.Log.e("NurVPN-THREAD", "to'xtatish oqimi xatosi: ${t.message}", t); try { stopSelf() } catch (_: Throwable) { }
            }
            }.start()
            return START_NOT_STICKY
        }

        // ═══ START (ilovadan, tile'dan yoki Always-on VPN'dan) ═══
        // ★ FIX123-SYSRESTART: haqiqiy START keldi — tizim tiklash rejimidan chiqamiz
        if (isSystemRestart) {
            Log.i(TAG, "✅ Haqiqiy START — tizim tiklash rejimi bekor qilindi")
            isSystemRestart = false
        }
        isPaused = false
        lastConnectIntent = intent
        masqueMtuStep = -1   // NV-MTU-AUTO: foydalanuvchi yangi ulanishi - configdagi MTU bilan boshlanadi
        startForegroundWithNotif()
        runConnect(intent, opSeq.incrementAndGet())
        return START_NOT_STICKY
    }

    /** Eski serverni yopib, yangisini fon oqimida ishga tushiradi. */
    private fun runConnect(src: Intent?, my: Long) {
        Thread {
            // ═══════════════════════════════════════════════════════════
            //  ★ TUZATISH #12 (BUG #3): TO'LIQ himoya
            //
            //  Ilgari bu Thread'da try-catch YO'Q edi. `connectLocked`
            //  himoyalangan bo'lsa ham, `cleanup()` yoki boshqa kod
            //  istisno tashlasa — THREAD crash → PROCESS o'ladi →
            //  Android xizmatni qayta ishga tushiradi → ON/OFF LOOP.
            //
            //  Endi har qanday istisno ushlanadi, logga yoziladi va
            //  foydalanuvchiga xabar beriladi. Loop BO'LMAYDI.
            // ═══════════════════════════════════════════════════════════
            try {
                // ★ FIX123-SYSRESTART: tizim tiklash — umuman ulanmaymiz
                if (isSystemRestart) {
                    Log.w(TAG, "connect[$my] BEKOR — tizim tiklash rejimi")
                    return@Thread
                }
                // NV-SUB-04: limit tugagan obunaga ulanmaymiz (Tile / Always-on yo'li ham)
                if (server == null && limitBlocks(src)) return@Thread
                synchronized(lifecycleLock) {
                    if (opSeq.get() != my) {
                        Log.i(TAG, "connect[$my] bekor qilindi (yangi amal bor)")
                    } else {
                        val hadServer = server != null
                        // NV-KS-02: AVVAL bloklaymiz (eski tunnel hali tirik), KEYIN eskisini yopamiz
                        if (hadServer) {
                            startBlockTun()
                            broadcast("reconnecting")
                        }
                        cleanup(keepBlock = true)
                        if (hadServer) {
                            // blok faol bo'lsa kutish xavfsiz (leak yo'q); bo'lmasa avvalgidek qisqa
                            try { Thread.sleep(if (blockTun != null) 1500L else 300L) } catch (_: InterruptedException) {}
                        }
                        connectLocked(src, my)
                    }
                }
            } catch (t: Throwable) {
                // ★ KRITIK: bu yerda hech qachon crash bo'lmasin
                Log.e(TAG, "runConnect[$my] KUTILMAGAN XATO", t)
                com.nurvpn.app.core.LogBuffer.add(
                    "FATAL-GUARD: ${t.javaClass.simpleName}: ${t.message}")
                // ★ C5: KUTILMAGAN uzilish — foydalanuvchi to'xtatmagan,
                //   tunnel o'zi o'lgan. Kill-switch yoqilgan bo'lsa BLOKLAYMIZ.
                if (sessionUp) applyKillSwitch(false)   // NV-KS-02
                try { cleanup(keepBlock = true) } catch (_: Throwable) {}
                consecutiveFailures.incrementAndGet()
                try {
                    broadcast("error", t.message ?: t.javaClass.simpleName)
                } catch (_: Throwable) {}
                try { if (sessionUp && blockTun != null) holdBlocked() else stopSelf() } catch (_: Throwable) {}   // NV-KS-02
            }
        }.apply { name = "NurVPN-connect" }.start()
    }

    // ===================================================================
    // NV-SUB-04: obuna limiti. UI yo'lidan tashqari kirishlar (Tile, Always-on, qayta ulanish) uchun xavfsizlik
    // to'ri. Eskirgan ma'lumotga ishonmaymiz: bloklashdan OLDIN obuna holati tarmoqdan qayta tekshiriladi.
    // Xato / noma'lum holatda ULANAMIZ (fail-open). UI "Baribir ulanish" tanlovi: prefs `limit_bypass_link`.
    // ===================================================================
    private fun limitStateForLink(link: String?, timeoutMs: Int): SubLimit.State {
        if (link == null) return SubLimit.State.OK
        val ctx = applicationContext
        val subs = com.nurvpn.app.storage.SubscriptionStore.load(ctx)
        val servers = com.nurvpn.app.storage.ServerStore.load(ctx)
        val sub = SubLimit.findSub(subs, servers, link) ?: return SubLimit.State.OK
        var st = SubLimit.state(sub)
        if (st != SubLimit.State.OK && SubLimit.refreshInfo(ctx, sub, timeoutMs)) {
            com.nurvpn.app.storage.SubscriptionStore.save(ctx, subs)
            st = SubLimit.state(sub)
        }
        return st
    }

    private fun postLimitNotice(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val pi = PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            nm.notify(NOTIF_ID + 1, NotificationCompat.Builder(this, CH_ID)
                .setContentTitle(getString(R.string.nv_limit_title))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build())
        } catch (_: Throwable) { }
    }

    /** connectLocked() bilan bir xil: intentda link yo'q bo'lsa (Always-on / Tile) - oxirgi tanlangan server. */
    private fun resolveLink(src: Intent?): String? {
        val prefs = getSharedPreferences("main", Context.MODE_PRIVATE)
        var link = src?.getStringExtra(MainActivity.EXTRA_LINK)
        if (link == null && src?.getStringExtra(MainActivity.EXTRA_AWG) == null &&
            prefs.getString("protocol", MainActivity.PROTO_XRAY) != MainActivity.PROTO_AWG) {
            link = prefs.getString("current_link", null)
        }
        return link
    }

    /** true - ulanish bekor qilindi (bildirishnoma + xato yuborildi). */
    private fun limitBlocks(src: Intent?): Boolean {
        try {
            val link = resolveLink(src) ?: return false   // AWG / MASQUE: obuna yo'q
            if (getSharedPreferences("main", Context.MODE_PRIVATE).getString("limit_bypass_link", null) == link) return false
            val st = limitStateForLink(link, 6000)
            if (st == SubLimit.State.OK) return false
            val msg = getString(if (st == SubLimit.State.TRAFFIC) R.string.nv_notif_limit_traffic
                                else R.string.nv_notif_limit_expired)
            Log.w(TAG, "LIMIT: $st - ulanish bekor qilindi")
            postLimitNotice(msg)
            broadcast("error", msg)
            if (sessionUp && blockTun != null) holdBlocked() else stopSelf()
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "limitBlocks: ${t.message}")
            return false
        }
    }

    // ===================================================================
    // NV-SUB-07: limit tugagani sababli internet yo'q bo'lsa - obuna yangilanishini KUTAMIZ. Polling emas: kamayib
    // boruvchi chastotada (5, 15, 30, 60 daqiqa), faqat xizmat tirik va limit holatida. Limit tiklansa - UI yangilanadi
    // va tunnel AVTOMATIK qayta ulanadi (blok-birinchi tartibda).
    // ===================================================================
    private val limitRecheckMinutes = longArrayOf(5, 15, 30, 60)
    @Volatile private var limitRecheckIdx = 0
    @Volatile private var limitRecheckLink: String? = null
    private val limitRecheckRunnable = Runnable { runLimitRecheck() }

    private fun scheduleLimitRecheck(link: String?) {
        if (link == null) return
        limitRecheckLink = link
        limitRecheckIdx = 0
        networkRestartHandler.removeCallbacks(limitRecheckRunnable)
        networkRestartHandler.postDelayed(limitRecheckRunnable, limitRecheckMinutes[0] * 60_000L)
    }

    private fun cancelLimitRecheck() {
        limitRecheckLink = null
        networkRestartHandler.removeCallbacks(limitRecheckRunnable)
    }

    private fun runLimitRecheck() {
        val link = limitRecheckLink ?: return
        Thread {
            val st = try { limitStateForLink(link, 8000) } catch (_: Throwable) { SubLimit.State.EXPIRED }
            if (limitRecheckLink == null) return@Thread          // bu orada bekor qilingan
            if (st == SubLimit.State.OK) {
                limitRecheckLink = null
                Log.i(TAG, "LIMIT: obuna yangilandi - qayta ulanamiz")
                updateNotification(getString(R.string.nv_notif_limit_renewed), withActions = true)
                sendBroadcast(Intent(MainActivity.ACTION_BROADCAST).setPackage(packageName)
                    .putExtra(MainActivity.EXTRA_STATE, "sub_info"))
                scheduleNetworkRestart(1000L)
            } else if (limitRecheckIdx + 1 < limitRecheckMinutes.size) {
                limitRecheckIdx++
                networkRestartHandler.postDelayed(limitRecheckRunnable, limitRecheckMinutes[limitRecheckIdx] * 60_000L)
            }
        }.apply { name = "NurVPN-limitwait"; isDaemon = true }.start()
    }

    // ===================================================================
    // NV-LX-02: sing-box'ni ishga tushirish. Xato bo'lsa AVTOMATIK pasaytirib qayta uriniladi:
    //   1) lx18 bloki (`lx`) bilan;
    //   2) o'sha config `lx`siz (o'tsa - bu libbox `lx` / with_lx_idle_suspend'ni qo'llamaydi: keyingi safar
    //      `lx` umuman qo'shilmaydi; bayroq: prefs `lx_unsupported`);
    //   3) hamon xato va TUN'da IPv6 bo'lsa - IPv4 rejimida.
    // Har bosqichdagi xato matni LogBuffer'ga yoziladi (sababini aniq ko'rish uchun).
    // ===================================================================
    private fun startWithFallbacks(
        srv: CommandServer, cfg: org.json.JSONObject, cfgJson: String,
        awg: String?, link: String?, dns: String, ipv6Blocked: Boolean, dnsLeakOn: Boolean
    ) {
        val prefs = getSharedPreferences("main", Context.MODE_PRIVATE)
        var lastErr: Throwable? = null

        fun tryStart(json: String, label: String): Boolean {
            return try {
                srv.startOrReloadService(json, io.nekohasekai.libbox.OverrideOptions())
                lastConfigJson = json
                Log.i(TAG, "start OK [$label]")
                true
            } catch (e: Throwable) {
                lastErr = e
                Log.w(TAG, "start XATO [$label]: ${e.message}")
                com.nurvpn.app.core.LogBuffer.add("START XATO [$label]: ${e.message}")
                false
            }
        }

        fun attempt(json: String, label: String): Boolean {
            var lxJson: String? = null
            if (!prefs.getBoolean("lx_unsupported", false)) {
                try {
                    val o = org.json.JSONObject(json)
                    if (SingBoxConfig.applyLx(o)) lxJson = o.toString(2)
                } catch (_: Throwable) { }
            }
            if (lxJson == null) return tryStart(json, label)
            if (tryStart(lxJson, "$label+lx")) return true
            if (tryStart(json, label)) {
                prefs.edit().putBoolean("lx_unsupported", true).apply()
                com.nurvpn.app.core.LogBuffer.add("LX o'chirildi: bu libbox `lx` blokini qo'llamaydi")
                return true
            }
            return false
        }

        if (attempt(cfgJson, "asosiy")) return

        var hadV6 = false
        val inb = cfg.optJSONArray("inbounds")
        if (inb != null) for (i in 0 until inb.length()) {
            val o = inb.optJSONObject(i)
            if (o != null && o.optString("type") == "tun" &&
                (o.optJSONArray("address")?.toString() ?: "").contains(":")) hadV6 = true
        }
        if (hadV6 && !ipv6Blocked) {
            com.nurvpn.app.core.LogBuffer.add("IPv6 TUN ochilmadi - IPv4 rejimida qayta uriniladi")
            val cfg4 = if (awg != null) SingBoxConfig.buildAwgConfig(awg, dns, true, activeMasqueMtu())
                       else SingBoxConfig.buildFullConfig(link!!, dns, "", true, this, dnsLeakProtect = dnsLeakOn)
            if (attempt(cfg4.toString(2), "ipv4")) return
        }

        // NV-MTU-AUTO: MASQUE config ochilmadi — MTU ni 1280..1420 oralig'ida almashtirib urinamiz.
        val isMasqueCfg = cfg.optJSONArray("outbounds")?.optJSONObject(0)?.optString("type") == "masque"
        if (isMasqueCfg && awg != null) {
            val steps = SingBoxConfig.MASQUE_MTU_STEPS
            for (i in steps.indices) {
                if (i == masqueMtuStep) continue
                val m = steps[i]
                try {
                    val c = SingBoxConfig.buildAwgConfig(awg, dns, ipv6Blocked || hadV6, m)
                    if (attempt(c.toString(2), "mtu=$m")) {
                        masqueMtuStep = i
                        Log.w(TAG, "MTU-AUTO: config ochilmadi - MTU=$m bilan ishladi")
                        com.nurvpn.app.core.LogBuffer.add("MTU-AUTO: config ochilmadi -> MTU=$m bilan ishladi")
                        return
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "MTU-AUTO: MTU=$m xato: ${e.message}")
                }
            }
        }
        throw lastErr ?: Exception("sing-box ishga tushmadi")
    }

    private fun hideForeground() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)   // minSdk 24: eski stopForeground(true) shoxi kerak emas
        } catch (t: Throwable) {
            Log.w(TAG, "stopForeground xato: ${t.message}")
        }
    }

    private fun startForegroundWithNotif() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(
                CH_ID, getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            })
        }
        val pi = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CH_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_connecting))
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(pi)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(buildPauseAction(false))
            .addAction(buildStopAction())
            .addAction(buildSettingsAction())
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
            Log.i(TAG, "startForeground OK: enabled=${nm.areNotificationsEnabled()}")
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground FAIL: ${t.message}", t)
        }
    }

    private fun buildPauseAction(isPaused: Boolean): NotificationCompat.Action {
        val label = if (isPaused) getString(R.string.notif_action_resume)
                    else getString(R.string.notif_action_pause)
        val icon = if (isPaused) android.R.drawable.ic_media_play
                   else android.R.drawable.ic_media_pause
        val i = Intent(this, NurVpnService::class.java).apply {
            if (isPaused) putExtra(MainActivity.EXTRA_RESUME, true)
            else putExtra(MainActivity.EXTRA_PAUSE, true)
        }
        val pi = PendingIntent.getService(this, if (isPaused) 3 else 2, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Action.Builder(icon, label, pi).build()
    }

    private fun buildStopAction(): NotificationCompat.Action {
        val i = Intent(this, NurVpnService::class.java).apply {
            putExtra(MainActivity.EXTRA_STOP, true)
        }
        val pi = PendingIntent.getService(this, 1, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            getString(R.string.notif_action_stop), pi).build()
    }

    private fun buildSettingsAction(): NotificationCompat.Action {
        val i = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 4, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_preferences,
            getString(R.string.notif_action_settings), pi).build()
    }

    private fun broadcast(state: String, err: String? = null) {
        lastState = state
        when (state) {
            "connected" -> TunnelState.isConnected = true
            "disconnected", "error", "paused" -> TunnelState.isConnected = false
        }

        val i = Intent(MainActivity.ACTION_BROADCAST)
        i.setPackage(packageName)
        i.putExtra(MainActivity.EXTRA_STATE, state)
        if (err != null) i.putExtra(MainActivity.EXTRA_ERR, err)
        sendBroadcast(i)

        try {
            android.service.quicksettings.TileService.requestListeningState(
                this,
                android.content.ComponentName(this, NurVpnTileService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "Tile refresh xato: ${t.message}")
        }
    }

    // ═══════ CONNECT (lifecycleLock ichida chaqiriladi) ═══════
    private fun connectLocked(intent: Intent?, my: Long) {
        val prefs = getSharedPreferences("main", Context.MODE_PRIVATE)
        var link = intent?.getStringExtra(MainActivity.EXTRA_LINK)
        var awg = intent?.getStringExtra(MainActivity.EXTRA_AWG)

        // Always-on VPN yoki tizim ishga tushirgan bo'lsa — oxirgi tanlangan server
        if (link == null && awg == null) {
            if (prefs.getString("protocol", MainActivity.PROTO_XRAY) == MainActivity.PROTO_AWG) {
                awg = prefs.getString("current_awg", null)
            } else {
                link = prefs.getString("current_link", null)
            }
        }

        // DNS faqat IP bo'lishi shart (hostname bo'lsa sing-box DNS'ni hal qila olmaydi)
        var dns = (prefs.getString("dns", "1.1.1.1") ?: "1.1.1.1").trim()
        if (!SingBoxConfig.isIpAddress(dns)) dns = "1.1.1.1"

        try {
            if (link == null && awg == null) {
                throw Exception(getString(R.string.error_no_server))
            }

            val ipv6Blocked = IPv6Blocker.isBlocked(this)
            // ★ TUZATISH #7: DNS leak sozlamasi config'ga ham uzatiladi.
            //   (Avval u faqat VpnService route'larida ishlatilardi va
            //    sing-box konfiguratsiyasiga umuman yetib bormasdi.)
            val dnsLeakOn = DNSLeakProtection.isEnabled(this)
            val cfg = if (awg != null) {
                Log.i(TAG, "AWG rejimi: ${awg.length} belgi config")
                // NV-MTU-AUTO: oldingi urinishlarda tanlangan MTU (bo'lmasa config MTU'si)
                SingBoxConfig.buildAwgConfig(awg, dns, ipv6Blocked, activeMasqueMtu())
            } else {
                SingBoxConfig.buildFullConfig(
                    link!!, dns, "", ipv6Blocked, this,
                    dnsLeakProtect = dnsLeakOn)
            }
            val cfgJson = cfg.toString(2)
            com.nurvpn.app.core.LogBuffer.clear()
            com.nurvpn.app.core.LogBuffer.add("CONNECT " + describeConfig(cfg))
            Log.i(TAG, "Config tayyor: ${cfgJson.length} belgi")

            // Parollar bor config faqat debug build'da diskka yoziladi
            val debuggable = (applicationInfo.flags and
                android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val cfgFile = File(filesDir, "config.json")
            if (debuggable) runCatching { cfgFile.writeText(cfgJson) }
            else runCatching { cfgFile.delete() }

            // Haqiqiy (VPN bo'lmagan) tarmoq — openTun'dan oldin aniqlaymiz
            underlyingNetwork = pickPhysicalNetwork()

            // filesDir ishlatamiz (MIUI'da cacheDir'da flock timeout beradi)
            // STALE_STATE_FIX: ulanishdan oldin eski work/ va config tozalanadi
            // (crash/force-stop holatlarida eski Cloudflare WARP sessiyasi qolib ketmasin)
            val workDir = File(filesDir, "work")
            if (workDir.exists()) {
                val _sz = workDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
                workDir.deleteRecursively()
                Log.i(TAG, "work/ tozalandi (ulanishdan oldin): ${_sz / 1024} KB")
            }
            runCatching { File(filesDir, "config.json").delete() }
            workDir.mkdirs()
            val setup = SetupOptions()
            setup.basePath = filesDir.absolutePath
            setup.workingPath = workDir.absolutePath
            setup.tempPath = workDir.absolutePath
            setup.fixAndroidStack = true
            setup.debug = debuggable
            Libbox.setup(setup)
            Log.i(TAG, "Libbox.setup OK: ${workDir.absolutePath}")

            // ★ Config'ni ishga tushirishdan oldin tekshiramiz — aniq xato matni chiqadi
            try {
                Libbox.checkConfig(cfgJson)
            } catch (t: Throwable) {
                throw Exception("Config xato: ${t.message}")
            }

            val srv = Libbox.newCommandServer(handler, platform)
            server = srv
            srv.start()
            Log.i(TAG, "CommandServer.start OK")

            // NV-LX-02: lx18 bloki + IPv6 / lx muvaffaqiyatsiz bo'lsa avtomatik pasaytirib qayta urinish
            startWithFallbacks(srv, cfg, cfgJson, awg, link, dns, ipv6Blocked, dnsLeakOn)
            Log.i(TAG, "startOrReloadService OK")
            if (tun == null) {
                throw Exception("TUN yaratilmadi: Split Tunneling va Kill Switch ziddiyati bo'lishi mumkin.")
            }

            // Shu orada STOP / yangi START kelgan bo'lsa — holatni "connected" qilmaymiz
            if (opSeq.get() != my) {
                Log.i(TAG, "connect[$my]: ulanish paytida bekor qilindi")
                // ★ C5: bu connect bekor qilindi, lekin TUNNEL OCHILGAN.
                //   Blokni ochmasak — blok abadiy qolib, internet o'ladi.
                //   (Yangi amal o'zi blokni boshqaradi, shuning uchun
                //    bu yerda ochish xavfsiz.)
                applyKillSwitch(true)
                return
            }
            // ★ C5: tunnel TIKLANDI — kill-switch blokini ochamiz.
            applyKillSwitch(true)
            sessionUp = true   // NV-KS-02
            holdRetryCount.set(0)
            networkRestartHandler.removeCallbacks(holdRetryRunnable)
            broadcast("connected")
            startHealthWatch() // NV-KS-06
            updateNotification(getString(R.string.notif_connected), withActions = true)
        } catch (t: Throwable) {
            Log.e(TAG, "connect fail", t)
            com.nurvpn.app.core.LogBuffer.add("ERROR: ${t.message}")
            // ★ C5: ulanish muvaffaqiyatsiz — tunnel YO'Q, bloklaymiz.
            if (sessionUp) applyKillSwitch(false)   // NV-KS-02: seans bor edi - bloklaymiz
            cleanup(keepBlock = true)
            if (opSeq.get() == my) {
                val held = sessionUp && blockTun != null
                // avto-qayta urinishlarda har safar "Xato" toast'i chiqmasin (faqat birinchi uzilishda)
                if (!(held && holdRetryCount.get() > 0)) broadcast("error", t.message ?: "noma'lum xato")
                if (held) holdBlocked() else stopSelf()
            }
        }
    }

    /** Config xulosasi (parol/UUID/kalitlarsiz) — log ulashish uchun. */
    private fun describeConfig(cfg: org.json.JSONObject): String {
        return try {
            val ob = cfg.optJSONArray("endpoints")?.optJSONObject(0)
                ?: cfg.optJSONArray("outbounds")?.optJSONObject(0)
                ?: return "?"
            val tls = ob.optJSONObject("tls")
            val tr = ob.optJSONObject("transport")
            val inb = cfg.optJSONArray("inbounds")?.optJSONObject(0)
            val dnsT = cfg.optJSONObject("dns")?.optJSONArray("servers")
                ?.optJSONObject(0)?.optString("type")
            "type=${ob.optString("type")} server=${ob.optString("server")}:${ob.optInt("server_port")} " +
                "flow=${ob.optString("flow")} transport=${tr?.optString("type") ?: "tcp"} " +
                "tls=${tls != null} reality=${tls?.has("reality") == true} " +
                "utls=${tls?.optJSONObject("utls")?.optString("fingerprint") ?: "-"} " +
                "sni=${tls?.optString("server_name") ?: "-"} " +
                "alpn=${tls?.optJSONArray("alpn")?.toString() ?: "-"} " +
                "insecure=${tls?.optBoolean("insecure") ?: false} " +
                "stack=${inb?.optString("stack")} mtu=${inb?.optInt("mtu")} dns=$dnsT"
        } catch (t: Throwable) {
            "?"
        }
    }

    /** Notification matnini yangilash. */
    private fun updateNotification(text: String, withActions: Boolean = false) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val pi = PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE)
            val builder = NotificationCompat.Builder(this, CH_ID)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentIntent(pi)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            if (withActions) {
                builder.addAction(buildPauseAction(isPaused))
                builder.addAction(buildStopAction())
                builder.addAction(buildSettingsAction())
            }
            nm.notify(NOTIF_ID, builder.build())
        } catch (t: Throwable) {
            Log.e(TAG, "updateNotification fail: ${t.message}", t)
        }
    }

    private fun cleanup(keepBlock: Boolean = false) {
        stopHealthWatch()   // NV-KS-06
        cancelLimitRecheck()   // NV-SUB-07
        // ★ FIX122-LOOP: keyingi ulanishda baseline qayta yozilsin
        resetNetworkBaseline()
        runCatching { server?.closeService() }
        runCatching { server?.close() }
        runCatching { tun?.close() }
        // NV-KS-02: qayta ulanish oqimlarida bloklovchi TUN yopilmaydi - yangi TUN uni o'zi almashtiradi
        if (!keepBlock) runCatching { blockTun?.close() }
        server = null
        tun = null
        if (!keepBlock) blockTun = null
        // Kesh va vaqtinchalik fayllarni tozalash
        try {
            val workDir = java.io.File(filesDir, "work")
            if (workDir.exists()) {
                val size = workDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
                workDir.deleteRecursively()
                android.util.Log.i("NurVPN-Svc", "work tozalandi: " + (size / 1024) + " KB")
            }
            java.io.File(filesDir, "config.json").takeIf { it.exists() }?.delete()
            java.io.File(filesDir, "configuration.json").takeIf { it.exists() }?.delete()
        } catch (t: Throwable) {
            android.util.Log.w("NurVPN-Svc", "cache tozalash xato: " + t.message)
        }
    }

    override fun onDestroy() {
        opSeq.incrementAndGet()
        sessionUp = false   // NV-KS-02
        networkRestartHandler.removeCallbacksAndMessages(null)
        hideForeground()
        // Og'ir yopish ishi asosiy oqimda emas
        Thread {
            try { synchronized(lifecycleLock) { cleanup() } } catch (t: Throwable) {
                android.util.Log.e("NurVPN-THREAD", "Thread xatosi: ${t.message}", t)
            } finally {
                isActive = false
            }
        }.apply { name = "NurVPN-destroy" }.start()
        // Xato bildirilgan bo'lsa, uni "disconnected" bilan bosib yubormaymiz
        if (lastState != "error" && lastState != "disconnected") {
            broadcast("disconnected")
        }
        super.onDestroy()
    }

    override fun onRevoke() {
        // Boshqa VPN ilova ulanishni egallab oldi
        opSeq.incrementAndGet()
        // ★ C5: kill-switch yoqilgan bo'lsa — trafikni bloklaymiz
        applyKillSwitch(false)
        broadcast("disconnected")
        Thread { try {
            synchronized(lifecycleLock) { cleanup() }
            stopSelf()
        } catch (t: Throwable) {
            android.util.Log.e("NurVPN-THREAD", "to'xtatish oqimi xatosi: ${t.message}", t); try { stopSelf() } catch (_: Throwable) { }
        }
        }.start()
    }
}

// ═══════════ BINARY RUNNER (endi kerak emas) ═══════════
